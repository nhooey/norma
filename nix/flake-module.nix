{
  normaFlake,
  defaultHarnessSpecs,
}:
{
  flake-parts-lib,
  ...
}:
{
  options.perSystem = flake-parts-lib.mkPerSystemOption (
    {
      config,
      lib,
      pkgs,
      system,
      ...
    }:
    let
      cfg = config.norma;

      resolveCatalogDescriptor =
        entry:
        if builtins.isAttrs entry && entry ? passthru && entry.passthru ? checkFragmentsBySkill then
          {
            kind = "by_skill";
            package_root = "${entry}";
            by_skill = lib.mapAttrs (_: p: "${p}") entry.passthru.checkFragmentsBySkill;
          }
        else if builtins.isAttrs entry && entry ? passthru && entry.passthru ? checkFragments then
          {
            kind = "single";
            path = "${entry.passthru.checkFragments}";
          }
        else if builtins.isAttrs entry then
          {
            kind = "package";
            path = "${entry}";
          }
        else
          {
            kind = "single";
            path = "${entry}";
          };

      catalogDescriptors = map resolveCatalogDescriptor cfg.catalogs;

      catalogsManifest = pkgs.writeText "norma-catalogs.json" (builtins.toJSON catalogDescriptors);

      commonEnv = {
        normaBin = "${cfg.package}/bin/norma";
        normaPolicy = "${cfg.policyFile}";
        normaRepoRoot = "${cfg.repoRoot}";
        normaOutDir = cfg.outDir;
        normaCatalogsManifest = catalogsManifest;
        normaSkillsManifest = if cfg.skillsManifest != null then "${cfg.skillsManifest}" else "";
        normaEphemeral = if cfg.ephemeral then "1" else "0";
        normaHarnessSpecs = if cfg.harnessSpecs != null then "${cfg.harnessSpecs}" else "";
        normaRunnersConfig = if cfg.runnersConfig != null then "${cfg.runnersConfig}" else "";
        normaBaselineFile = if cfg.baselineFile != null then "${cfg.baselineFile}" else "";
      };

      mkNormaHookRun =
        stage: filesPlaceholder:
        "if command -v norma >/dev/null 2>&1; then norma run --stage ${stage} --dir ${cfg.outDir} --files ${filesPlaceholder}; else nix develop -c sh -c 'if command -v norma >/dev/null 2>&1; then exec norma \"$@\"; else exec nix run .#norma -- \"$@\"; fi' _ run --stage ${stage} --dir ${cfg.outDir} --files ${filesPlaceholder}; fi";

      preCommitJobs = [
        {
          name = "norma-pre-commit";
          run = mkNormaHookRun "pre-commit" "{staged_files}";
          stage_fixed = false;
        }
      ];

      prePushJobs = [
        {
          name = "norma-pre-push";
          run = mkNormaHookRun "pre-push" "{push_files}";
          stage_fixed = false;
        }
      ];
    in
    {
      options.norma = {
        enable = lib.mkEnableOption "norma check-policy drift, wiring, nix-check, and effective-enforcement outputs";

        package = lib.mkOption {
          type = lib.types.package;
          default = normaFlake.packages.${system}.default;
          defaultText = lib.literalExpression "norma.packages.\${system}.default";
          description = "The norma CLI package used to run drift, wiring, nix-check, and enforcement builds.";
        };

        policyFile = lib.mkOption {
          type = lib.types.either lib.types.path lib.types.str;
          default = "norma.yaml";
          description = "Path to norma.yaml (relative to repoRoot or a Nix path/store path).";
        };

        catalogs = lib.mkOption {
          type = lib.types.listOf (
            lib.types.either lib.types.path (lib.types.either lib.types.str lib.types.package)
          );
          default = [ ];
          description = "Check-fragments catalogs (file paths, relative strings, packages, or derivations with passthru.checkFragments, passthru.checkFragmentsBySkill, or catalog.json + check-fragments/).";
        };

        skillsManifest = lib.mkOption {
          type = lib.types.nullOr lib.types.path;
          default = null;
          description = "Optional path to .agents/skills.yaml used to filter plural checkFragmentsBySkill and catalog.json-backed skill catalogs to active skills and expanded families.";
        };

        ephemeral = lib.mkOption {
          type = lib.types.bool;
          default = false;
          description = "When true, disable tracked .norma/ drift checking and run norma resolve + norma run --stage nix-check hermetically in $TMPDIR/.norma with zero committed .norma/ directory required.";
        };

        harnessSpecs = lib.mkOption {
          type = lib.types.nullOr (lib.types.either lib.types.path lib.types.package);
          default = defaultHarnessSpecs.packages.${system}.registry;
          defaultText = lib.literalExpression "agent-harness-specs.packages.\${system}.registry";
          description = "Pinned agent-harness-specs registry path or derivation.";
        };

        repoRoot = lib.mkOption {
          type = lib.types.path;
          description = "Repository source tree containing policy, tracked .norma/ outputs, and observed hook/CI configs.";
        };

        outDir = lib.mkOption {
          type = lib.types.str;
          default = ".norma";
          description = "Relative directory under repoRoot holding reconciled norma artifacts.";
        };

        extraTools = lib.mkOption {
          type = lib.types.listOf lib.types.package;
          default = [ ];
          description = "Additional tool packages placed on PATH for checks.<system>.norma-nix-check.";
        };

        runnersConfig = lib.mkOption {
          type = lib.types.nullOr (lib.types.either lib.types.path lib.types.str);
          default = null;
          description = "Optional trusted runners.yaml path for hermetic offline SARIF 2.1.0 tool adapters in nix-check.";
        };

        baselineFile = lib.mkOption {
          type = lib.types.nullOr (lib.types.either lib.types.path lib.types.str);
          default = null;
          description = "Optional compact .norma/baseline.yaml or SARIF 2.1.0 path for offline ratchet gating in nix-check.";
        };

        astGrepStage = lib.mkOption {
          type = lib.types.str;
          default = "nix-check";
          description = "Lifecycle stage whose generated sgconfig.yml is exposed through config.norma.astGrepConfigPath.";
        };

        driftCheck = {
          enable = lib.mkOption {
            type = lib.types.bool;
            default = true;
            description = "Export an offline norma check drift verification derivation under checks.";
          };

          name = lib.mkOption {
            type = lib.types.str;
            default = "norma-drift";
            description = "Attribute name under perSystem checks for the drift check.";
          };
        };

        wiringCheck = {
          enable = lib.mkOption {
            type = lib.types.bool;
            default = true;
            description = "Export an offline norma audit-wiring verification derivation under checks.";
          };

          name = lib.mkOption {
            type = lib.types.str;
            default = "norma-wiring";
            description = "Attribute name under perSystem checks for the wiring audit.";
          };
        };

        nixCheck = {
          enable = lib.mkOption {
            type = lib.types.bool;
            default = true;
            description = "Export a hermetic norma run --stage nix-check derivation under checks.";
          };

          name = lib.mkOption {
            type = lib.types.str;
            default = "norma-nix-check";
            description = "Attribute name under perSystem checks for the nix-check stage runner.";
          };
        };

        effectiveEnforcementPackage = {
          enable = lib.mkOption {
            type = lib.types.bool;
            default = true;
            description = "Export a package emitting effective-enforcement.yaml for offline downstream consumers.";
          };

          name = lib.mkOption {
            type = lib.types.str;
            default = "norma-effective-enforcement";
            description = "Attribute name under perSystem packages for the effective-enforcement derivation.";
          };
        };

        astGrepConfigPath = lib.mkOption {
          type = lib.types.path;
          readOnly = true;
          description = "Path to the staged ast-grep sgconfig.yml consumable by nix-dev-modules astGrepChecks.";
        };

        lefthook = {
          no_auto_install = lib.mkOption {
            type = lib.types.bool;
            readOnly = true;
            description = "Always true so lefthook never invokes lefthook install or shadows global Git hooks.";
          };

          preCommitJobs = lib.mkOption {
            type = lib.types.listOf (lib.types.attrsOf lib.types.anything);
            readOnly = true;
            description = "Composable lefthook pre-commit job list delegating to norma run --stage pre-commit.";
          };

          prePushJobs = lib.mkOption {
            type = lib.types.listOf (lib.types.attrsOf lib.types.anything);
            readOnly = true;
            description = "Composable lefthook pre-push job list delegating to norma run --stage pre-push.";
          };
        };
      };

      config = lib.mkMerge [
        {
          norma.lefthook = {
            no_auto_install = true;
            inherit preCommitJobs prePushJobs;
          };
        }
        (lib.mkIf cfg.enable {
          norma.astGrepConfigPath = "${cfg.repoRoot}/${cfg.outDir}/stages/${cfg.astGrepStage}/sgconfig.yml";

          checks =
            lib.optionalAttrs (cfg.driftCheck.enable && !cfg.ephemeral) {
              ${cfg.driftCheck.name} = pkgs.runCommand cfg.driftCheck.name commonEnv (
                builtins.readFile ./scripts/run-norma-drift
              );
            }
            // lib.optionalAttrs cfg.wiringCheck.enable {
              ${cfg.wiringCheck.name} = pkgs.runCommand cfg.wiringCheck.name commonEnv (
                builtins.readFile ./scripts/run-norma-wiring
              );
            }
            // lib.optionalAttrs cfg.nixCheck.enable {
              ${cfg.nixCheck.name} = pkgs.runCommand cfg.nixCheck.name (
                commonEnv
                // {
                  nativeBuildInputs = cfg.extraTools;
                }
              ) (builtins.readFile ./scripts/run-norma-nix-check);
            };

          packages = lib.optionalAttrs cfg.effectiveEnforcementPackage.enable {
            ${cfg.effectiveEnforcementPackage.name} =
              pkgs.runCommand cfg.effectiveEnforcementPackage.name commonEnv
                (builtins.readFile ./scripts/build-effective-enforcement);
          };
        })
      ];
    }
  );
}
