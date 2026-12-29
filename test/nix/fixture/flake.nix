{
  description = "Synthetic consumer fixture wired with norma.flakeModules.default";

  outputs =
    { norma, ... }:
    {
      imports = [ norma.flakeModules.default ];
      perSystem.norma.enable = true;
    };
}
