import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.net.StandardProtocolFamily;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Main {
    private static final Set<String> AUDIO_EXTENSIONS = Set.of(
            ".mp3", ".flac", ".wav", ".ogg", ".opus", ".m4a", ".aac", ".wma", ".aiff", ".ape"
    );
    private static final Pattern COMMAND_PATTERN = Pattern.compile("\\\"command\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"");
    private static final Pattern INDEX_PATTERN = Pattern.compile("\\\"index\\\"\\s*:\\s*(-?\\d+)");
    private static final Pattern VALUE_PATTERN = Pattern.compile("\\\"value\\\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)");

    private final Path musicDirectory;
    private final Path socketPath = Path.of(System.getProperty("java.io.tmpdir"), "music-widget-" + ProcessHandle.current().pid() + ".sock");
    private final List<Path> songs = new ArrayList<>();
    private final Random random = new Random();
    private final Object outputLock = new Object();

    private volatile Process mpv;
    private volatile Ipc ipc;
    private int index = -1;
    private int volume = 70;
    private boolean shuffle;
    private boolean repeat;
    private boolean paused = true;
    private double position;
    private double duration;
    private ScheduledExecutorService updates;

    private Main(Path directory) throws IOException {
        musicDirectory = directory.toAbsolutePath().normalize();
        Files.createDirectories(musicDirectory);
        scanLibrary();
    }

    public static void main(String[] args) throws Exception {
        Path directory = args.length > 0
                ? Path.of(args[0])
                : Path.of(System.getProperty("user.home"), "Desktop", "Music");
        Main app = new Main(directory);
        Runtime.getRuntime().addShutdownHook(new Thread(app::shutdown, "music-widget-shutdown"));
        app.sendLibrary();
        app.watchLibrary();
        app.startUpdates();
        app.sendState();
        app.readCommands();
    }

    private static String extension(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot);
    }

    private static String displayTitle(Path path) {
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private synchronized Path currentSong() {
        return index >= 0 && index < songs.size() ? songs.get(index) : null;
    }

    private synchronized void scanLibrary() throws IOException {
        Path previous = currentSong();
        List<Path> found = new ArrayList<>();
        try (var paths = Files.walk(musicDirectory)) {
            paths.filter(Files::isRegularFile)
                    .filter(path -> AUDIO_EXTENSIONS.contains(extension(path)))
                    .forEach(found::add);
        }
        found.sort(Comparator.comparing(path -> musicDirectory.relativize(path).toString().toLowerCase(Locale.ROOT)));
        songs.clear();
        songs.addAll(found);
        index = previous == null ? (songs.isEmpty() ? -1 : 0) : songs.indexOf(previous);
    }

    private void watchLibrary() {
        Thread watcher = new Thread(() -> {
            try (WatchService service = FileSystems.getDefault().newWatchService()) {
                registerDirectories(musicDirectory, service);
                while (!Thread.currentThread().isInterrupted()) {
                    WatchKey key = service.take();
                    boolean changed = !key.pollEvents().isEmpty();
                    key.reset();
                    if (changed) {
                        registerDirectories(musicDirectory, service);
                        synchronized (this) {
                            scanLibrary();
                            sendLibrary();
                            sendState();
                        }
                    }
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Exception error) {
                sendError("Music folder watcher stopped: " + error.getMessage());
            }
        }, "music-folder-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    private void registerDirectories(Path root, WatchService service) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path directory : paths.filter(Files::isDirectory).toList()) {
                directory.register(service,
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_DELETE,
                        StandardWatchEventKinds.ENTRY_MODIFY);
            }
        }
    }

    private void startUpdates() {
        updates = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "mpv-state-updates");
            thread.setDaemon(true);
            return thread;
        });
        updates.scheduleAtFixedRate(() -> {
            Ipc client = ipc;
            if (client == null) return;
            try {
                Object newPosition = client.getProperty("time-pos");
                Object newDuration = client.getProperty("duration");
                Object newPaused = client.getProperty("pause");
                synchronized (this) {
                    if (newPosition instanceof Number number) position = number.doubleValue();
                    if (newDuration instanceof Number number) duration = number.doubleValue();
                    if (newPaused instanceof Boolean value) paused = value;
                    sendState();
                }
            } catch (IOException error) {
                sendError("MPV connection lost: " + error.getMessage());
                stopPlayer();
                sendState();
            }
        }, 0, 500, TimeUnit.MILLISECONDS);
    }

    private void readCommands() throws IOException {
        try (BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = input.readLine()) != null) {
                Matcher commandMatcher = COMMAND_PATTERN.matcher(line);
                if (!commandMatcher.find()) continue;
                String command = commandMatcher.group(1);
                try {
                    synchronized (this) {
                        switch (command) {
                            case "toggle" -> togglePlayback();
                            case "play" -> playSelectedSong();
                            case "next" -> nextSong();
                            case "previous" -> previousSong();
                            case "shuffle" -> { shuffle = !shuffle; sendState(); }
                            case "repeat" -> { repeat = !repeat; sendState(); }
                            case "select" -> selectSong(readInt(INDEX_PATTERN, line, -1));
                            case "seek" -> seek(readDouble(VALUE_PATTERN, line, 0));
                            case "volume" -> setVolume((int) readDouble(VALUE_PATTERN, line, volume));
                            case "rescan" -> { scanLibrary(); sendLibrary(); sendState(); }
                            case "quit" -> { shutdown(); return; }
                            default -> sendError("Unknown command: " + command);
                        }
                    }
                } catch (Exception error) {
                    sendError(error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
                }
            }
        }
    }

    private void togglePlayback() throws Exception {
        if (ipc == null) {
            if (index < 0 && !songs.isEmpty()) index = 0;
            playSelectedSong();
            return;
        }
        Object currentPause = ipc.getProperty("pause");
        boolean pauseNext = !(currentPause instanceof Boolean value && value);
        ipc.setProperty("pause", pauseNext);
        paused = pauseNext;
        sendState();
    }

    private void playSelectedSong() throws Exception {
        if (songs.isEmpty()) {
            sendError("No music files found. Add audio files to " + musicDirectory);
            sendState();
            return;
        }
        if (index < 0 || index >= songs.size()) index = 0;
        Path song = currentSong();
        stopPlayer();
        Files.deleteIfExists(socketPath);

        try {
            mpv = new ProcessBuilder(
                    "mpv",
                    "--no-video",
                    "--no-terminal",
                    "--idle=yes",
                    "--input-ipc-server=" + socketPath,
                    "--volume=" + volume,
                    song.toString()
            ).redirectError(ProcessBuilder.Redirect.PIPE).start();
        } catch (IOException error) {
            throw new IOException("Could not start MPV. Check that mpv is installed: " + error.getMessage(), error);
        }

        Process launched = mpv;
        Thread diagnostics = new Thread(() -> readMpvDiagnostics(launched), "mpv-diagnostics");
        diagnostics.setDaemon(true);
        diagnostics.start();

        boolean connected = false;
        for (int attempt = 0; attempt < 100; attempt++) {
            if (!launched.isAlive()) {
                int exitCode = launched.exitValue();
                mpv = null;
                throw new IOException("MPV exited before playback started (exit code " + exitCode + "). Check the service log for its error message.");
            }
            if (Files.exists(socketPath)) {
                try {
                    ipc = new Ipc(socketPath);
                    connected = true;
                    break;
                } catch (IOException ignored) {
                    Thread.sleep(50);
                }
            } else {
                Thread.sleep(50);
            }
        }
        if (!connected) {
            stopPlayer();
            throw new IOException("MPV did not create its control socket. Playback could not start.");
        }

        paused = false;
        position = 0;
        duration = 0;
        sendState();
    }

    private void readMpvDiagnostics(Process process) {
        try (BufferedReader errors = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = errors.readLine()) != null) {
                if (!line.isBlank()) sendDiagnostic(line);
            }
        } catch (IOException ignored) {
        }
    }

    private void nextSong() throws Exception {
        if (songs.isEmpty()) return;
        if (shuffle && songs.size() > 1) {
            int next = index;
            while (next == index) next = random.nextInt(songs.size());
            index = next;
        } else if (index + 1 < songs.size()) {
            index++;
        } else if (repeat) {
            index = 0;
        } else {
            stopPlayer();
            paused = true;
            position = 0;
            duration = 0;
            sendState();
            return;
        }
        playSelectedSong();
    }

    private void previousSong() throws Exception {
        if (ipc != null && position > 3) {
            ipc.setProperty("time-pos", 0);
            position = 0;
            sendState();
            return;
        }
        if (songs.isEmpty()) return;
        index = index <= 0 ? 0 : index - 1;
        playSelectedSong();
    }

    private void selectSong(int selectedIndex) throws Exception {
        if (selectedIndex < 0 || selectedIndex >= songs.size()) return;
        index = selectedIndex;
        playSelectedSong();
    }

    private void seek(double value) throws IOException {
        if (ipc == null) return;
        double safeValue = Math.max(0, Math.min(value, duration > 0 ? duration : value));
        ipc.setProperty("time-pos", safeValue);
        position = safeValue;
        sendState();
    }

    private void setVolume(int value) throws IOException {
        volume = Math.max(0, Math.min(100, value));
        if (ipc != null) ipc.setProperty("volume", volume);
        sendState();
    }

    private void stopPlayer() {
        Ipc oldConnection = ipc;
        ipc = null;
        if (oldConnection != null) oldConnection.close();
        Process oldProcess = mpv;
        mpv = null;
        if (oldProcess != null) {
            oldProcess.destroy();
            try {
                if (!oldProcess.waitFor(700, TimeUnit.MILLISECONDS)) oldProcess.destroyForcibly();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                oldProcess.destroyForcibly();
            }
        }
        try {
            Files.deleteIfExists(socketPath);
        } catch (IOException ignored) {
        }
    }

    private synchronized void sendLibrary() {
        StringBuilder json = new StringBuilder("{\"type\":\"library\",\"tracks\":[");
        for (int i = 0; i < songs.size(); i++) {
            if (i > 0) json.append(',');
            Path song = songs.get(i);
            String relative = musicDirectory.relativize(song).toString();
            json.append("{\"index\":").append(i)
                    .append(",\"title\":\"").append(jsonEscape(displayTitle(song)))
                    .append("\",\"path\":\"").append(jsonEscape(relative)).append("\"}");
        }
        json.append("]}");
        output(json.toString());
    }

    private synchronized void sendState() {
        Path song = currentSong();
        String title = song == null ? "Choose a song" : displayTitle(song);
        Path parent = song == null ? null : musicDirectory.relativize(song).getParent();
        String artist = song == null ? musicDirectory.toString() : (parent == null ? "Local music" : parent.toString());
        output("{\"type\":\"state\",\"index\":" + index
                + ",\"title\":\"" + jsonEscape(title) + "\",\"artist\":\"" + jsonEscape(artist)
                + "\",\"playing\":" + (!paused && ipc != null)
                + ",\"position\":" + position + ",\"duration\":" + duration
                + ",\"volume\":" + volume + ",\"shuffle\":" + shuffle + ",\"repeat\":" + repeat + "}");
    }

    private void sendError(String message) {
        output("{\"type\":\"error\",\"message\":\"" + jsonEscape(message == null ? "Unknown error" : message) + "\"}");
    }

    private void sendDiagnostic(String message) {
        output("{\"type\":\"diagnostic\",\"message\":\"" + jsonEscape(message) + "\"}");
    }

    private void output(String line) {
        synchronized (outputLock) {
            System.out.println(line);
            System.out.flush();
        }
    }

    private static String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    private static int readInt(Pattern pattern, String input, int fallback) {
        return (int) readDouble(pattern, input, fallback);
    }

    private static double readDouble(Pattern pattern, String input, double fallback) {
        Matcher matcher = pattern.matcher(input);
        if (!matcher.find()) return fallback;
        try {
            return Double.parseDouble(matcher.group(1));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private void shutdown() {
        if (updates != null) updates.shutdownNow();
        stopPlayer();
    }

    private static final class Ipc {
        private static final Pattern REQUEST_ID = Pattern.compile("\\\"request_id\\\"\\s*:\\s*(\\d+)");
        private static final Pattern ERROR = Pattern.compile("\\\"error\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"");
        private static final Pattern DATA = Pattern.compile("\\\"data\\\"\\s*:\\s*(\\\"(?:\\\\.|[^\\\"])*\\\"|-?\\d+(?:\\.\\d+)?|true|false|null)");

        private final SocketChannel channel;
        private final BufferedReader reader;
        private final BufferedWriter writer;
        private long requestCounter;

        private Ipc(Path path) throws IOException {
            channel = SocketChannel.open(StandardProtocolFamily.UNIX);
            channel.configureBlocking(true);
            channel.connect(UnixDomainSocketAddress.of(path));
            reader = new BufferedReader(new InputStreamReader(Channels.newInputStream(channel), StandardCharsets.UTF_8));
            writer = new BufferedWriter(new OutputStreamWriter(Channels.newOutputStream(channel), StandardCharsets.UTF_8));
        }

        synchronized Object getProperty(String property) throws IOException {
            return request("get_property", property);
        }

        synchronized void setProperty(String property, Object value) throws IOException {
            request("set_property", property, value);
        }

        private Object request(String command, Object... arguments) throws IOException {
            long requestId = ++requestCounter;
            StringJoiner commandJson = new StringJoiner(",", "[", "]");
            commandJson.add(jsonString(command));
            for (Object argument : arguments) {
                if (argument instanceof Number || argument instanceof Boolean) commandJson.add(argument.toString());
                else commandJson.add(jsonString(String.valueOf(argument)));
            }
            writer.write("{\"command\":" + commandJson + ",\"request_id\":" + requestId + "}");
            writer.newLine();
            writer.flush();

            String line;
            while ((line = reader.readLine()) != null) {
                Matcher idMatcher = REQUEST_ID.matcher(line);
                if (!idMatcher.find() || Long.parseLong(idMatcher.group(1)) != requestId) continue;
                Matcher errorMatcher = ERROR.matcher(line);
                if (errorMatcher.find() && !"success".equals(errorMatcher.group(1))) {
                    throw new IOException("MPV rejected '" + command + "': " + errorMatcher.group(1));
                }
                Matcher dataMatcher = DATA.matcher(line);
                if (!dataMatcher.find()) return null;
                String data = dataMatcher.group(1);
                if (data.equals("true") || data.equals("false")) return Boolean.parseBoolean(data);
                if (data.equals("null")) return null;
                if (data.startsWith("\"")) return data.substring(1, data.length() - 1);
                try {
                    return Double.parseDouble(data);
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            throw new IOException("MPV IPC disconnected");
        }

        private static String jsonString(String value) {
            return "\"" + jsonEscape(value) + "\"";
        }

        void close() {
            try {
                channel.close();
            } catch (IOException ignored) {
            }
        }
    }
}
