{
  flake-parts,
  pkgs,
  system,
  normaFlake,
  harnessSpecs,
  normaPkg,
}:
let
  sidecarCatalog = (pkgs.writeText "synthetic-skill-sidecar" "placeholder") // {
    passthru.checkFragments = ./fixture/checks.yaml;
  };

  pluralBySkillCatalog =
    (pkgs.linkFarm "synthetic-plural-skills-by-skill" [
      {
        name = "catalog.json";
        path = ./fixture-skills/catalog/catalog.json;
      }
    ])
    // {
      passthru.checkFragmentsBySkill = {
        skill-a = ./fixture-skills/catalog/skill-a.yaml;
        skill-b = ./fixture-skills/catalog/skill-b.yaml;
        skill-c = ./fixture-skills/catalog/skill-c.yaml;
      };
    };

  catalogDirPackage = pkgs.linkFarm "synthetic-plural-skills-catalog-dir" [
    {
      name = "catalog.json";
      path = ./fixture-skills/catalog/catalog.json;
    }
    {
      name = "check-fragments/skill-a.yaml";
      path = ./fixture-skills/catalog/skill-a.yaml;
    }
    {
      name = "check-fragments/skill-b.yaml";
      path = ./fixture-skills/catalog/skill-b.yaml;
    }
    {
      name = "check-fragments/skill-c.yaml";
      path = ./fixture-skills/catalog/skill-c.yaml;
    }
  ];

  evalTracked =
    flake-parts.lib.evalFlakeModule
      {
        inputs = {
          inherit normaFlake;
        };
      }
      {
        systems = [ system ];
        imports = [ normaFlake.flakeModules.default ];

        perSystem = {
          _module.args.pkgs = pkgs;

          norma = {
            enable = true;
            package = normaPkg;
            policyFile = "norma.yaml";
            catalogs = [ sidecarCatalog ];
            inherit harnessSpecs;
            repoRoot = ./fixture;
            extraTools = [
              pkgs.ast-grep
              pkgs.rumdl
            ];
          };
        };
      };

  evalPluralBySkill =
    flake-parts.lib.evalFlakeModule
      {
        inputs = {
          inherit normaFlake;
        };
      }
      {
        systems = [ system ];
        imports = [ normaFlake.flakeModules.default ];

        perSystem = {
          _module.args.pkgs = pkgs;

          norma = {
            enable = true;
            ephemeral = true;
            package = normaPkg;
            policyFile = "norma.yaml";
            catalogs = [ pluralBySkillCatalog ];
            skillsManifest = ./fixture-skills/.agents/skills.yaml;
            inherit harnessSpecs;
            repoRoot = ./fixture-skills;
            extraTools = [
              pkgs.ast-grep
              pkgs.rumdl
            ];
          };
        };
      };

  evalCatalogDir =
    flake-parts.lib.evalFlakeModule
      {
        inputs = {
          inherit normaFlake;
        };
      }
      {
        systems = [ system ];
        imports = [ normaFlake.flakeModules.default ];

        perSystem = {
          _module.args.pkgs = pkgs;

          norma = {
            enable = true;
            ephemeral = true;
            package = normaPkg;
            policyFile = "norma.yaml";
            catalogs = [ catalogDirPackage ];
            skillsManifest = ./fixture-skills/.agents/skills.yaml;
            inherit harnessSpecs;
            repoRoot = ./fixture-skills;
            extraTools = [
              pkgs.ast-grep
              pkgs.rumdl
            ];
          };
        };
      };

  ps = evalTracked.config.allSystems.${system};
  pluralPs = evalPluralBySkill.config.allSystems.${system};
  catalogDirPs = evalCatalogDir.config.allSystems.${system};

  inherit (ps.norma) lefthook;
  astGrepPath = ps.norma.astGrepConfigPath;
  preCommitJob = builtins.head lefthook.preCommitJobs;
  prePushJob = builtins.head lefthook.prePushJobs;
in
assert lefthook.no_auto_install == true;
assert preCommitJob.stage_fixed == false;
assert prePushJob.stage_fixed == false;
assert builtins.hasContext astGrepPath;
assert pkgs.lib.strings.hasSuffix "/.norma/stages/nix-check/sgconfig.yml" astGrepPath;
assert ps.checks ? norma-drift;
assert ps.checks ? norma-wiring;
assert ps.checks ? norma-nix-check;
assert ps.packages ? norma-effective-enforcement;
assert !(pluralPs.checks ? norma-drift);
assert pluralPs.checks ? norma-nix-check;
assert pluralPs.packages ? norma-effective-enforcement;
assert !(catalogDirPs.checks ? norma-drift);
assert catalogDirPs.checks ? norma-nix-check;
assert catalogDirPs.packages ? norma-effective-enforcement;
{
  inherit (ps.checks) norma-drift norma-wiring norma-nix-check;
  inherit (ps.packages) norma-effective-enforcement;
  inherit astGrepPath lefthook;
  pluralNixCheck = pluralPs.checks.norma-nix-check;
  pluralEffectiveEnforcement = pluralPs.packages.norma-effective-enforcement;
  catalogDirNixCheck = catalogDirPs.checks.norma-nix-check;
  catalogDirEffectiveEnforcement = catalogDirPs.packages.norma-effective-enforcement;
}
