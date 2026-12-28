{ pkgs }:
rec {
  pinnedJdk = pkgs.jdk25;
  pinnedClojure = pkgs.clojure.override { jdk = pinnedJdk; };
}
