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

  eval =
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

  ps = eval.config.allSystems.${system};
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
{
  inherit (ps.checks) norma-drift norma-wiring norma-nix-check;
  inherit (ps.packages) norma-effective-enforcement;
  inherit astGrepPath lefthook;
}
