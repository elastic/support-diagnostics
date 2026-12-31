# How to contribute

This is a tool used by the Elastic Support team to collect the necessary data to troubleshoot problems. For new features or enhancements, open a github issue to discuss before submitting a pull request.

## Getting Started

### Using IntelliJ IDEA

- Clone the project
- In IntelliJ, use `New -> Project from Existing Sources...`
- Select `Import project from external model` and use the `Maven` option
- Use the default options for the Project
- You will need to add the following to the POM file
  ```xml
  <orderEntry type="module-library" scope="RUNTIME">
    <library>
      <CLASSES>
        <root url="file://$MODULE_DIR$/src/main/resources" />
      </CLASSES>
      <JAVADOC />
      <SOURCES />
    </library>
  </orderEntry>
  ```
- Using the `Run` menu and select `Edit Configurations...`. Use the `+` to add an `Application` configuration.
  - Main class: `co.elastic.support.diagnostics.DiagnosticApp`
  - Program arguments (example): `-o ~/tmp/diag-output -h localhost -u elastic --passwordText changeme`. Put whatever arguments you would like to run the application with as default.

### Running Buildkite CI on a fork pull request

Buildkite does not automatically build pull requests opened from forks, to
avoid running untrusted code with CI credentials. If you are a maintainer and
want to run the Buildkite pipeline against a fork PR, comment
`buildkite test this <commit-sha>` on the PR, naming the exact commit to build
(a full or GitHub-UI-abbreviated SHA, at least 7 hex characters). This is
handled by
[`.github/workflows/buildkite-pr-command.yml`](.github/workflows/buildkite-pr-command.yml),
which only triggers a build for commenters with write/maintain/admin access to
this repository, and refuses to build if the hash is missing, malformed, does
not match the PR's current head commit, or names a commit that was **pushed to
GitHub at/after the comment**.

Fork PRs naturally must be checked before running builds.

### Releasing

A release has two parts:

- Publishing a GitHub Release runs
  [`.github/workflows/publish-release.yml`](.github/workflows/publish-release.yml),
  which builds the project and attaches `diagnostics-<version>-dist.zip` and its
  `.sha256` checksum to the release.
- A manually approved step in the Buildkite pipeline
  ([`.buildkite/default-pipeline.yml`](.buildkite/default-pipeline.yml))
  publishes `co.elastic.support:diagnostics` to Maven Central through the
  [Central Portal](https://central.sonatype.com).

1. Set `version` in `gradle.properties` to the release version (for example
   `9.6.0`) and merge it to `main`.
2. Create and publish a GitHub Release from that commit (select the commit as
   the target, not the branch), whose tag is `v` followed by that version (for
   example `v9.6.0`). Saving it as a draft first is
   fine; the workflow runs when the release is published. It fails if the tag and
   `gradle.properties` disagree. To re-run it for an existing tag, run the
   workflow manually from the Actions tab and enter the tag.
3. In the Buildkite build of that same commit on `main`, unblock
   **Publish to Maven Central?**. Only the `opex` team can unblock it. The step
   stops if the tag from step 2 does not point at the commit of that build. A
   version published to Maven Central cannot be changed or removed.
4. Check that the step succeeded. Maven Central usually shows the new version
   10 to 30 minutes after the deployment is published.

The Buildkite step reads its credentials from Vault, under
`kv/ci-shared/release-eng/team-release-secrets/support`: the Central Portal user
token from `maven_central`, and the GPG signing key from `gpg`.

#### Publishing manually

The same release can be published from a workstation, with a
[Central Portal user token](https://central.sonatype.org/publish/generate-portal-token/)
for an account allowed to publish to the `co.elastic` namespace and a GPG key
whose public key is on a key server. Provide the credentials as Gradle
properties, for example in `~/.gradle/gradle.properties`:

```properties
mavenCentralUsername=<token username>
mavenCentralPassword=<token password>
# Either sign with a local gpg agent...
signing.gnupg.keyName=<key id>
# ...or with an in-memory key (signingInMemoryKey, signingInMemoryKeyPassword).
```

Then run:

```
./gradlew publishAndReleaseToMavenCentral
```

`publishToMavenCentral` uploads without releasing, so the deployment can be
checked and released by hand on the
[Central Portal deployments page](https://central.sonatype.com/publishing/deployments).
Versions ending in `-SNAPSHOT` go to the Central Portal snapshot repository
instead. Signing is only required when a release version is uploaded to Maven
Central, so `./gradlew publishToMavenLocal` works without a GPG key.
