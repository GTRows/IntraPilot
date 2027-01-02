# Release verification laboratory

Use a reviewed synthetic validation package. Keep all receipts, harness files, TLS material and logs outside the repository. The tools never clear STARTUP_BLOCKED or RELEASE_BLOCKED. They do not run Gradle, sign a release, tag, upload, change the workstation firewall or contact a deployment.

## Independent offline verification

Run the verifier in offline mode on a machine with the approved verifier and all five IDEs already installed. Use the SHA-256 from the reviewed archive.

```sh
python3 scripts/verify-idea-matrix.py "$ZIP" --sha256 "$DIGEST" --verifier "$VERIFIER" \
  --ides "$IC252" "$IU253" "$IU261" "$IU262" "$IU263" --out "$FRESH_REPORT_DIRECTORY"
```

Keep the version-specific verdicts and the verifier log. The report binds the ZIP and verifier hashes to the five verdicts. Check experimental API use separately. A compatibility verdict does not imply safe operation.

## Windows check and isolated tests

Use Windows, PowerShell 7.4 or later, Python 3.11 or later, JDK 21, Docker with Linux containers supporting isolated internal bridges, a reviewed local Linux JDK 21 image pinned by SHA-256, the matching Linux x64 JNA library and the reviewed Kotlin compiler lib directory. The image needs a shell, GNU timeout, keytool, JFR, OpenSSL and fonts. It is never pulled by the script.

Use only the trusted local validation workspace. The harness contains executable test code and compiler inputs. Review them before use. The current offline overlay workflow supplies these inputs outside Git.

- `verified.json` contains the reviewed source commit, archive hash, overlay class and input counts and exact verifier verdicts. `inputs.json` maps source paths to hashes.
- `packed2/` holds the ZIP, verifier.exit and verifier directory. `patch/` holds compiled overlay classes. `IntraPilot/lib` contains the exact extracted JARs.
- `release-check.args` is a reviewed Windows Java argument file with the IntelliJ SDK path, explicit classpath, compiled Check launcher and selected synthetic tests. The runner copies SDK libraries, test classes and package JARs into a temporary staging directory. Do not point it at a user profile.

```powershell
python scripts/verify-release-lab.py $CandidateDirectory --sha256 $Digest --image $PinnedImage --jna $LinuxJna --compiler $KotlinLib --out $FreshReportDirectory
```

The check compares source files, patch classes, identity, compatibility range, Java baseline and verifier reports. It then runs both fixtures, verifies the public certificate against a random challenge and writes preflight.json. With project blockers present, exit 2 means local tests passed and publication remains on hold. Any test failure stops the run. Even exit 0 is local evidence only.

Both fixtures run without root, capabilities, host network, Docker socket or write access to host inputs. The container filesystem is read-only except for temporary runtime storage. Memory, CPU, process count and run time are bounded.

1. Offline mode requires loopback only and no IPv4 routes. It checks the selected tests, JNA initialization, JFR socket events and process origins. Only the JNA library lookup through ldconfig is expected.
2. HTTPS mode creates a temporary internal bridge without a host gateway or default route. A disposable server binds the container's own private address. Test PKI and synthetic credentials stay in temporary storage. The separate author key is never mounted. The test invokes the packaged IntelliJ integration and model clients using temporary approved bindings. It checks metadata and diff access, redaction, redirect refusal, 401 and 403 responses, revocation, rotation, service changes, model selection and credential separation. The bridge is removed after the run.

## Author identity

On the designated publishing account only, use `pwsh -NoProfile -File scripts/Manage-SigningIdentity.ps1 -Create` once. Repeat without `-Create` to verify the identity. It refuses implicit rotation or unexpected ACLs. The private bundle is protected by Windows CurrentUser DPAPI in the user-local IntraPilot-Signing directory. Only the certificate is public. No root trust is installed. A process running as that user can access the key. This is not a portable backup. Plan separate controlled recovery before changing profiles.

The publisher identity and Marketplace account authorization are separate. After release review, use a controlled signing step, verify the signed artifact and obtain Marketplace access via the authorized publisher. Keep credentials outside shell history, source, logs and test containers.

## Deployment evidence still needed

Follow [SECURITY.md](../../SECURITY.md) in full. The fixtures do not constitute a production gateway or an actual Bitbucket installation. JVM events do not cover all native activity, DNS, subprocess descendants or host traffic.

- Compare a control IDE with a plugin-enabled IDE in a representative isolated deployment. Observe DNS, connections and child processes outside the JVM. Use synthetic actions across startup, idle, migration, chat, editing, tools, errors, restarts and delayed activity.
- Verify the gateway's own egress controls and request routing with correlated server-side evidence. Demonstrate independent denial for terminal, run and debug subprocesses. Reconcile enabled write and execution features with the reviewed contract.
- On an approved internal Bitbucket test service, exercise paging, redirects, permission changes, credential changes and switch behavior in flight. Correlate the model and Bitbucket requests using synthetic identifiers without recording secrets.
- Check all feature switches and local usage persistence, privacy, concurrent accounting and dashboard behavior. Review the release archive, native dependencies, licenses, signing and operator evidence. Keep user acceptance and observed technical evidence distinct.
