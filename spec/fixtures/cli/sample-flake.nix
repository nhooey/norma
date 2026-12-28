{
  outputs =
    { norma, ... }:
    {
      imports = [ norma.flakeModules.default ];
    };
}
