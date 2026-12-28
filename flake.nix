{
  description = "Skill-agnostic Clojure check-policy composer emitting staged native tool configs and objective effective-enforcement facts";

  inputs = {
    # Rolling unstable for JDK 25, GraalVM native-image, and current clj-nix toolchains.
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

    flake-parts = {
      url = "github:hercules-ci/flake-parts";
      inputs.nixpkgs-lib.follows = "nixpkgs";
    };

    systems.url = "github:nix-systems/default";

    clj-nix = {
      url = "github:jlesquembre/clj-nix";
      inputs = {
        nixpkgs.follows = "nixpkgs";
        devshell.follows = "";
      };
    };

    agent-harness-specs = {
      url = "github:nhooey/agent-harness-specs";
      inputs = {
        flake-parts.follows = "flake-parts";
        nixpkgs.follows = "nixpkgs";
        systems.follows = "systems";
      };
    };
  };

  outputs =
    {
      self,
      flake-parts,
      systems,
      clj-nix,
      ...
    }@inputs:
    flake-parts.lib.mkFlake { inherit inputs; } {
      systems = import systems;

      imports = [
        flake-parts.flakeModules.partitions
      ];

      flake.flakeModules = rec {
        norma = import ./nix/flake-module.nix {
          normaFlake = self;
          defaultHarnessSpecs = inputs.agent-harness-specs;
        };
        default = norma;
      };

      partitionedAttrs = {
        checks = "dev";
        devShells = "dev";
        formatter = "dev";
      };

      partitions.dev = {
        extraInputsFlake = ./dev;
        module.imports = [ ./dev/flake-module.nix ];
      };

      perSystem =
        {
          pkgs,
          lib,
          ...
        }:
        let
          toolchain = import ./nix/toolchain.nix { inherit pkgs; };
          normaVersion = lib.strings.trim (builtins.readFile ./resources/norma/VERSION);

          normaSrc = lib.fileset.toSource {
            root = ./.;
            fileset = lib.fileset.unions [
              ./deps.edn
              ./deps-lock.json
              ./resources
              ./src
            ];
          };

          baseCljModule = {
            jdk = toolchain.pinnedJdk;
            projectSrc = normaSrc;
            name = "io.github.nhooey/norma";
            version = normaVersion;
            main-ns = "norma.core";
          };

          norma-jvm = clj-nix.lib.mkCljApp {
            inherit pkgs;
            modules = [
              (
                baseCljModule
                // {
                  customJdk.enable = false;
                  nativeImage.enable = false;
                }
              )
            ];
          };

          norma-leyden-jar = pkgs.runCommand "norma-leyden-jar-${normaVersion}" {
            normaJvm = norma-jvm;
          } (builtins.readFile ./tools/stage-leyden-jar);

          norma-leyden = pkgs.runCommand "norma-leyden-${normaVersion}" {
            normaLeydenJar = norma-leyden-jar;
            pinnedJdk = toolchain.pinnedJdk;
            runtimeShell = pkgs.runtimeShell;
            meta.mainProgram = "norma";
          } (builtins.readFile ./tools/build-leyden);

          supportsGraal = !(pkgs.stdenv.hostPlatform.isDarwin && pkgs.stdenv.hostPlatform.isx86_64);

          norma-graal = clj-nix.lib.mkCljApp {
            inherit pkgs;
            modules = [
              (
                baseCljModule
                // {
                  customJdk.enable = false;
                  nativeImage = {
                    enable = true;
                    extraNativeImageBuildArgs = [
                      "--initialize-at-build-time"
                      "-H:+ReportExceptionStackTraces"
                    ];
                  };
                }
              )
            ];
          };

          schemas = pkgs.runCommand "norma-schemas-${normaVersion}" {
            normaJvm = norma-jvm;
            pinnedJdk = toolchain.pinnedJdk;
          } (builtins.readFile ./tools/export-schemas);

          conformance-fixtures = pkgs.runCommand "norma-conformance-fixtures-${normaVersion}" {
            src = ./spec/fixtures/schemas;
          } (builtins.readFile ./tools/export-conformance-fixtures);

          defaultNorma = if supportsGraal then norma-graal else norma-leyden;
        in
        {
          packages = {
            inherit
              conformance-fixtures
              norma-jvm
              norma-leyden
              schemas
              ;
            norma = defaultNorma;
            default = defaultNorma;
          }
          // lib.optionalAttrs supportsGraal {
            inherit norma-graal;
          };
        };
    };
}
