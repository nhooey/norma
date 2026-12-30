{
  inputs,
  ...
}:
{
  imports = [
    inputs.devshell.flakeModule
    inputs.nix-dev-modules.flakeModules.default
    inputs.self.flakeModules.default
    inputs.treefmt-nix.flakeModule
  ];

  perSystem =
    {
      config,
      lib,
      pkgs,
      system,
      ...
    }:
    let
      toolchain = import ../nix/toolchain.nix { inherit pkgs; };
      inherit (toolchain) pinnedJdk pinnedClojure;
      cljPkgs = pkgs.extend inputs.clj-nix.overlays.default;
      supportsGraal = !(pkgs.stdenv.hostPlatform.isDarwin && pkgs.stdenv.hostPlatform.isx86_64);

      mkConformanceCheck =
        name: targetPkg:
        pkgs.runCommand "norma-conformance-${name}" {
          referenceBin = "${config.packages.norma-jvm}/bin/norma";
          targetBin = "${targetPkg}/bin/norma";
          cliFixtures = ../spec/fixtures/cli;
          NORMA_HARNESS_SPECS_DIR = inputs.agent-harness-specs.packages.${system}.registry;
          nativeBuildInputs = [
            pkgs.diffutils
            pkgs.rumdl
          ];
        } (builtins.readFile ../tools/check-conformance-cli);

      depsCache = cljPkgs.mk-deps-cache {
        clojure = pinnedClojure;
        jdk = pinnedJdk;
        lockfile = ../deps-lock.json;
      };

      cljSrc = lib.fileset.toSource {
        root = ../.;
        fileset = lib.fileset.unions [
          ../deps.edn
          ../tests.edn
          ../.cljfmt.edn
          ../.clj-kondo
          ../resources
          ../spec
          ../src
          ../test
          ../tools
        ];
      };

      flakeModuleEval = import ../test/nix/eval-module.nix {
        inherit pkgs system;
        inherit (inputs) flake-parts;
        normaFlake = inputs.self;
        harnessSpecs = inputs.agent-harness-specs.packages.${system}.registry;
        normaPkg = config.packages.default;
      };
    in
    {
      clojureRepl = {
        enable = true;
        aliases = "-M:test:dev";
        clojurePackage = pinnedClojure;
        junit = {
          enable = true;
          projectName = "norma";
        };
      };

      nixPerf = {
        enable = true;
        projectName = "norma";
        devShell.name = "default";
        gitPerf = {
          enable = true;
          junit.command = "tests-junit";
        };
      };

      norma = {
        enable = true;
        package = config.packages.default;
        policyFile = "norma.yaml";
        catalogs = [ "checks/self.yaml" ];
        repoRoot = ../.;
        extraTools = [
          pkgs.ast-grep
          pkgs.clj-kondo
          pkgs.rumdl
        ];
      };

      nixDevModules = {
        devFlakeInputShadowing.enable = true;
        flakeLockHygiene.enable = true;

        lefthook = {
          enable = true;
          root = ../.;
          noAutoInstall = config.norma.lefthook.no_auto_install;
          preCommit = {
            treefmt.run = "if command -v treefmt >/dev/null 2>&1; then treefmt --fail-on-change {staged_files}; else nix fmt -- --fail-on-change {staged_files}; fi";
            extraJobs = config.norma.lefthook.preCommitJobs;
          };
          prePush = {
            clojure = {
              enable = true;
              run = "if command -v clj-kondo >/dev/null 2>&1; then clj-kondo --lint {push_files}; else nix develop -c clj-kondo --lint {push_files}; fi";
            };
            nix.enable = true;
            plans = {
              enable = true;
              run = "if command -v plans >/dev/null 2>&1; then plans check; else nix develop -c plans check; fi";
            };
          };
        };

        plansCheck = {
          enable = true;
          root = ../.;
          plansPackage = inputs.declarative-plans.packages.${system}.plans;
        };

        treefmtPresets = {
          enable = true;
          yaml = true;
          markdownSentencePerLinePkg = inputs.document-skills.packages.${system}.markdown-sentence-per-line;
        };
      };

      treefmt = {
        programs.cljfmt.enable = true;
        settings.global.excludes = [
          ".norma/**"
          "test/nix/fixture/.norma/**"
        ];
      };

      checks = {
        clj-kondo = pkgs.runCommand "norma-clj-kondo" {
          src = cljSrc;
          nativeBuildInputs = [ pkgs.clj-kondo ];
        } (builtins.readFile ../tools/check-clj-kondo);

        schemas = pkgs.runCommand "norma-check-schemas" {
          inherit (config.packages) schemas;
          fixtures = config.packages.conformance-fixtures;
          defaultsYaml = ../resources/norma/defaults.yaml;
          nativeBuildInputs = [
            pkgs.check-jsonschema
            pkgs.jq
          ];
        } (builtins.readFile ../tools/check-schemas);

        target-config-verify = pkgs.runCommand "norma-target-config-verify" {
          inherit depsCache;
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
            pkgs.ast-grep
            pkgs.clj-kondo
            pkgs.golangci-lint
            pkgs.ruff
            pkgs.rumdl
            pkgs.shellcheck
            pkgs.statix
          ];
        } (builtins.readFile ../tools/check-target-configs);

        tests = pkgs.runCommand "norma-tests" {
          inherit depsCache;
          src = cljSrc;
          NORMA_HARNESS_SPECS_DIR = inputs.agent-harness-specs.packages.${system}.registry;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
          ];
        } (builtins.readFile ../tools/check-tests);

        conformance-jvm = mkConformanceCheck "jvm" config.packages.norma-jvm;
        conformance-leyden = mkConformanceCheck "leyden" config.packages.norma-leyden;

        flake-module-test = pkgs.runCommand "norma-flake-module-test" {
          driftCheck = flakeModuleEval.norma-drift;
          wiringCheck = flakeModuleEval.norma-wiring;
          nixCheck = flakeModuleEval.norma-nix-check;
          effectiveEnforcement = flakeModuleEval.norma-effective-enforcement;
          astGrepConfigPath = flakeModuleEval.astGrepPath;
          inherit (flakeModuleEval)
            pluralNixCheck
            pluralEffectiveEnforcement
            catalogDirNixCheck
            catalogDirEffectiveEnforcement
            ;
          normaBin = "${config.packages.default}/bin/norma";
          harnessSpecs = inputs.agent-harness-specs.packages.${system}.registry;
          failFixture = ../test/nix/fixture-ephemeral-fail;
          failCatalogsManifest = pkgs.writeText "fail-catalogs.json" (
            builtins.toJSON [
              {
                kind = "single";
                path = "${../test/nix/fixture-skills/catalog/skill-c.yaml}";
              }
            ]
          );
          runNormaNixCheck = ../nix/scripts/run-norma-nix-check;
          nativeBuildInputs = [
            pkgs.ast-grep
            pkgs.rumdl
          ];
        } (builtins.readFile ../tools/check-flake-module);
      }
      // lib.optionalAttrs supportsGraal {
        conformance-graal = mkConformanceCheck "graal" config.packages.norma-graal;
      };

      devshells.default = {
        devshell = {
          name = "norma-dev";
          motd = ''
            {bold}{14}Entering norma dev shell{reset}
            Run {bold}menu{reset} to list available commands.
          '';
          startup.link-jdk.text = ''
            ln -sfn ${pinnedJdk} "$PRJ_ROOT/nix-jdk"
          '';
        };

        env = [
          {
            name = "NORMA_HARNESS_SPECS_DIR";
            value = "${inputs.agent-harness-specs.packages.${system}.registry}";
          }
        ];

        packages = [
          cljPkgs.deps-lock
          config.treefmt.build.wrapper
          inputs.declarative-plans.packages.${system}.plans
          pkgs.ast-grep
          pkgs.babashka
          pkgs.check-jsonschema
          pkgs.clj-kondo
          pkgs.cljfmt
          pkgs.git
          pkgs.jq
          pkgs.rumdl
        ];

        commands = [
          # build
          {
            category = "build";
            command = ''nix build .#norma-graal "$@"'';
            help = "Build the GraalVM native-image norma package";
            name = "build-graal";
          }
          {
            category = "build";
            command = ''nix build .#norma-jvm "$@"'';
            help = "Build the base AOT uberjar norma package";
            name = "build-jvm";
          }
          {
            category = "build";
            command = ''nix build .#norma-leyden "$@"'';
            help = "Build the JDK 25 Project Leyden AOT cache norma package";
            name = "build-leyden";
          }

          # dev
          {
            category = "dev";
            command = "clj-kondo --lint src test";
            help = "Lint Clojure source and test namespaces";
            name = "lint";
          }
          {
            category = "dev";
            command = ''exec clojure -M -m norma.core "$@"'';
            help = "Run norma CLI directly from source without building a package";
            name = "norma";
          }
          {
            category = "dev";
            command = "clojure -M:test";
            help = "Run Kaocha tests with profiling timings";
            name = "tests";
          }
          {
            category = "dev";
            command = ''exec "$PRJ_ROOT/tools/update-deps" "$@"'';
            help = "Regenerate deps-lock.json from deps.edn";
            name = "update-deps";
          }
          {
            category = "dev";
            command = "nix flake update";
            help = "Update root flake.lock inputs";
            name = "update-flake";
          }
        ];
      };
    };
}
