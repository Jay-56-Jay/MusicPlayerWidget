{
  description = "Compact Java + GTK4 Layer Shell local music player";
  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
  outputs = { self, nixpkgs }:
    let
      system = "x86_64-linux";
      pkgs = import nixpkgs { inherit system; };
      pythonWithGtk = pkgs.python3.withPackages (p: [ p.pygobject3 ]);
      gtkRuntime = pkgs.lib.makeLibraryPath [ pkgs.gtk4 pkgs.gtk4-layer-shell pkgs.glib pkgs.gobject-introspection ];
    in {
      devShells.${system}.default = pkgs.mkShell {
        packages = with pkgs; [ jdk21 maven mpv pythonWithGtk gtk4 gtk4-layer-shell glib gobject-introspection ];
        shellHook = ''
          export GI_TYPELIB_PATH="${pkgs.gtk4}/lib/girepository-1.0:${pkgs.gtk4-layer-shell}/lib/girepository-1.0''${GI_TYPELIB_PATH:+:$GI_TYPELIB_PATH}"
          export LD_LIBRARY_PATH="${gtkRuntime}''${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
          echo "Music Player Widget environment"; java -version
          echo "Music folder: $HOME/Desktop/Music"
        '';
      };
    };
}
