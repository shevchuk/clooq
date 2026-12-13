{
  description = "clooq — schema-aware SQL for Clojure on top of HoneySQL";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
    flake-utils.url = "github:numtide/flake-utils";
  };

  outputs = { self, nixpkgs, flake-utils }:
    flake-utils.lib.eachDefaultSystem (system:
      let
        pkgs = nixpkgs.legacyPackages.${system};
        jdk = pkgs.jdk21;
        clojure = pkgs.clojure.override { inherit jdk; };
        postgresql = pkgs.postgresql_17;
        docs = pkgs.python3.withPackages (ps: [ ps.mkdocs ps.mkdocs-material ]);

        # Local throwaway PostgreSQL cluster in ./.pg (no docker, no root).
        pg-up = pkgs.writeShellScriptBin "pg-up" ''
          set -euo pipefail
          if [ ! -f "$PGDATA/PG_VERSION" ]; then
            mkdir -p "$PGDATA"
            initdb --auth=trust --username=postgres --encoding=UTF8 --no-locale -D "$PGDATA" >/dev/null
          fi
          if ! pg_ctl -D "$PGDATA" status >/dev/null 2>&1; then
            pg_ctl -D "$PGDATA" -l "$PGROOT/postgres.log" -w \
              -o "-k $PGROOT -p $PGPORT -c listen_addresses=localhost" start >/dev/null
          fi
          psql -U postgres -tAc "SELECT 1 FROM pg_database WHERE datname='clooq_test'" | grep -q 1 \
            || createdb -U postgres clooq_test
          echo "PostgreSQL is up: $CLOOQ_PG_URL"
        '';

        pg-down = pkgs.writeShellScriptBin "pg-down" ''
          pg_ctl -D "$PGDATA" -m fast stop || true
        '';
      in
      {
        devShells.default = pkgs.mkShell {
          packages = [ jdk clojure pkgs.clj-kondo postgresql pg-up pg-down
                       pkgs.plantuml pkgs.graphviz
                       docs ];

          shellHook = ''
            export JAVA_HOME=${jdk}
            export PGROOT="$PWD/.pg"
            export PGDATA="$PGROOT/data"
            export PGHOST="$PGROOT"
            export PGPORT=54329
            export PGUSER=postgres
            export CLOOQ_PG_URL="jdbc:postgresql://localhost:$PGPORT/clooq_test?user=postgres"
          '';
        };
      });
}
