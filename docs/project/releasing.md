# Releasing

For maintainers. A version on Clojars can never be replaced or removed, so releases go through
checks: `clojure -T:build deploy` refuses to run unless the working tree is clean and the tag
`v<version>` points at the commit being released.

1. Set `version` in `build.clj`. Run the tests, with `CLOOQ_PG_URL` set so the PostgreSQL
   tests run too (see [Development](development.md#development)).
2. Commit, then tag that commit: `git tag -a v0.0.2 -m v0.0.2`. The pom's SCM entry points at
   this tag. Push the commit and the tag.
3. Create a deploy token at clojars.org (Dashboard, Deploy Tokens). A token scoped to the group
   `net.clojars.shevchuk` works for a first release, when the artifact doesn't exist yet. Clojars
   no longer accepts your password for deploys. Keep the token out of the repository.
4. Check, then deploy:

   ```bash
   CLOJARS_USERNAME=<your clojars user> CLOJARS_PASSWORD=<deploy token> clojure -T:build check
   CLOJARS_USERNAME=<your clojars user> CLOJARS_PASSWORD=<deploy token> clojure -T:build deploy
   ```

   `check` runs the release checks and builds nothing; `deploy` runs them again, builds the jar
   and pushes it.

   A maintainer may keep a local helper, `scripts/deploy_to_clojars.sh`, that reads the
   credentials from `~/.clojars` and asks before deploying. It is git-ignored, so it isn't
   part of the repository.

To look at the artifact first without publishing, `clojure -T:build jar` writes
`target/clooq-<version>.jar` and `clojure -T:build install` puts it in your local `~/.m2`
(remove `~/.m2/repository/net/clojars/shevchuk` afterwards, so it can't hide the published one).
