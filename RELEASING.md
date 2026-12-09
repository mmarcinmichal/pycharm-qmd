# Releasing QMD Editor

## Every release

1. Add the user-facing highlights of the new version to `CHANGELOG.md` (they become *What's New* in the IDE).
2. Bump `pluginVersion` in `gradle.properties` and `version` / `date-released` in `CITATION.cff`, then commit.
3. Wait for a green [Build](https://github.com/mmarcinmichal/pycharm-qmd/actions/workflows/build.yml).
4. Tag and push:

   ```shell
   git tag -a v0.5.0 -m "QMD Editor 0.5.0"
   git push origin v0.5.0
   ```

`.github/workflows/release.yml` then builds the plugin, runs the Plugin Verifier, signs the ZIP and verifies the
signature (if the signing secrets exist), uploads it to the JetBrains Marketplace (if `PUBLISH_TOKEN` exists) and
attaches it to a GitHub Release.

## One-time setup: plugin signing

JetBrains recommends that authors sign their plugins: the signature proves that the ZIP comes from you and was not
modified. The Marketplace adds its own signature on top.

### 1. Create a private key and a certificate

Do this **outside the repository** (the `.gitignore` also blocks `*.pem`, `*.crt`, `*.key`). OpenSSL ships with Git
for Windows but is not on the PowerShell `PATH`, so create an alias first. In PowerShell:

```powershell
Set-Alias openssl "C:\Program Files\Git\usr\bin\openssl.exe"   # OpenSSL bundled with Git for Windows
mkdir $HOME\qmd-signing; cd $HOME\qmd-signing
# asks for a password that protects the key: keep it in your password manager
openssl genpkey -aes-256-cbc -algorithm RSA -pkeyopt rsa_keygen_bits:4096 -out private_encrypted.pem
# the certificate (asks for the key password); put your name in CN, preferably without diacritics
openssl req -new -x509 -days 365 -key private_encrypted.pem -subj "/CN=<Your name>" -out chain.crt
```

On Linux / macOS `openssl` is usually installed already; skip the alias.

Back up `private_encrypted.pem`, `chain.crt` and the password (e.g. in a password manager). Never commit them and
never send them to anyone. The certificate is valid for 365 days: renew it before it expires (repeat the
`openssl req` step) and update the `CERTIFICATE_CHAIN` secret.

### 2. Add the GitHub secrets

*Repository → Settings → Secrets and variables → Actions → New repository secret*:

| Secret                  | Value                                         |
|-------------------------|-----------------------------------------------|
| `CERTIFICATE_CHAIN`     | the whole content of `chain.crt`              |
| `PRIVATE_KEY`           | the whole content of `private_encrypted.pem`  |
| `PRIVATE_KEY_PASSWORD`  | the key password                              |

(or with the GitHub CLI: `gh secret set PRIVATE_KEY < private_encrypted.pem`, and so on).

### 3. Sign locally (optional, e.g. for the first Marketplace upload)

```powershell
$env:CERTIFICATE_CHAIN = Get-Content $HOME\qmd-signing\chain.crt -Raw
$env:PRIVATE_KEY = Get-Content $HOME\qmd-signing\private_encrypted.pem -Raw
$env:PRIVATE_KEY_PASSWORD = Read-Host "Key password"
.\gradlew signPlugin verifyPluginSignature
# -> build/distributions/pycharm-qmd-<version>-signed.zip
```

The variables live only in that PowerShell session.

## One-time setup: JetBrains Marketplace

1. Sign in at [plugins.jetbrains.com](https://plugins.jetbrains.com) with a JetBrains account and accept the
   developer agreement.
2. **The first version must be uploaded by hand**: *Upload plugin*, select the **signed** ZIP (see above), choose the
   license (Apache 2.0, link to `LICENSE`), the category and tags, add screenshots of the plugin in the IDE.
   JetBrains reviews new plugins before they are listed (usually a few working days).
3. Create a token: *your profile → My Tokens → Generate Token*, and add it as the `PUBLISH_TOKEN` repository secret.
   From then on, every pushed tag publishes the signed ZIP automatically (`./gradlew publishPlugin`).
