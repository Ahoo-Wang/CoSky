# cosky-migrate

Moves a CoSky 6.x installation to 8.0 in one cutover (design D33). The two generations cannot see each other, so
applications move together: there is no bridge and no period where both run.

It imports Configs, and reports what cannot be imported. Instances, users and roles do not migrate. See
[Moving from 6.x](../wiki/guide/upgrade-8.md) for the full cutover guide.

## Get it

Each [release](https://github.com/Ahoo-Wang/CoSky/releases) carries it as a zip file; run `bin/cosky-migrate` with JDK 21 or later. To build it instead, with JDK 21 installed:

```bash
./gradlew :migration:installDist
```

The tool is then at `migration/build/install/cosky-migrate/bin/cosky-migrate`.

## Cutover

1. Start the 8.0 server. It may use the same Redis as 6.x if that Redis meets design D31 (Redis 7.0 or later,
   `maxmemory-policy noeviction`): their keys do not overlap.
2. Rehearse while 6.x still runs, and read the report (`cosky-migration-report.md`, or `--report <path>`):

   ```bash
   COSKY_TOKEN=<token> cosky-migrate --source redis://<6.x-redis> --target http://<8.0-server> --dry-run
   ```

   For a Redis URI with a password, put it in `COSKY_SOURCE_URI` instead of `--source` so `ps` cannot see it. Add
   `--cluster` with comma-separated seed nodes for a 6.x Redis Cluster. Rename the services the report lists, and map
   any namespace 8.0 cannot accept with `--namespace <6.x>=<8.0>`, or leave one out with `--namespace <6.x>=`. The
   default namespace of 6.x, `cosky-{default}`, goes to `default`, and `{dev}` goes to `dev`. A namespace 6.x never
   listed has to be named this way too.
3. Rebuild people's roles and bindings from the report on 8.0. For applications, each 8.0 namespace comes with a
   built-in ServiceAccount of its own name, bound to `client` there, whose token its applications share.
4. Stop writing Configs to 6.x, and import. `--history` also brings the versions 6.x still holds; 8.0 keeps its newest 20.

   ```bash
   COSKY_TOKEN=<token> cosky-migrate --source redis://<6.x-redis> --target http://<8.0-server> --history
   ```

5. Move the applications to the 8.0 starter and stop 6.x. Applications register themselves. Fixed instances do not:
   create those from the report.

## Good to know

- Running it again continues an interrupted run and changes nothing else. A Config whose content on 8.0 matches no
  version left in 6.x was edited there, so it stays and is reported. To import it anyway, delete it on 8.0 first.
- A Config removed in 6.x has no current version and does not arrive. Revisions and timestamps start anew on 8.0.
- The format of a Config comes from the extension of its name, and an unknown extension is text. A name without one is
  YAML, which is what 6.x assumed unless `file-extension` said otherwise; `--default-format` changes that. Run
  again with another `--default-format`, it changes the format of those it imported, unless they were edited on 8.0,
  and lists them in the report.
- The report holds names, addresses and permissions, never the content of a Config, a password or a metadata value.
  The tool does not read password hashes at all.
- Exit code 0 means everything arrived, 1 that some Configs need attention, and 2 that it could not run or stopped early. Run `cosky-migrate --help` for the full option list.
