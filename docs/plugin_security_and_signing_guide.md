# Module plugin-api

# Plugin Security & Signing Guide

This guide outlines the security boundaries enforced by the Plugin Toolkit and provides step-by-step instructions on how to properly sign a plugin JAR and configure its verification key so it passes runtime verification.

## Sandbox & Security Boundaries

To protect the host application, the plugin engine enforces strict filesystem and execution boundaries for well-behaved plugins using `PluginContext`. Operations outside these constraints trigger a `SecurityException`.

### 1. Relative Path Sandboxing
Plugins are restricted to their assigned installation directories (`files/` and `cache/`) and temporary job sandboxes (`executionFileSystem`).
* **Allowed:** Accessing paths relatively (e.g., `data/settings.json`, `cache/temp.txt`).
* **Blocked:** Path traversal using `../`, absolute paths, Windows drive-relative paths (`C:file`), NTFS alternate data streams (`file:stream`), or symlinks/junctions escaping the sandbox root.

### 2. Strict Host Capability Paths
If the host application grants a plugin access to a specific directory (e.g., `/Users/name/Documents`), the plugin can only access that exact folder and its descendants via `context.hostFileSystem`.
* **Blocked:** Attempting to access prefix-matching sibling folders (e.g., `/Users/name/Documents_private`).
* **Best Practice:** Always route external file I/O through `context.hostFileSystem` rather than raw `java.io.File`, and avoid shell interpreters (`cmd.exe /c`, `sh -c`) when launching helper subprocesses.

### 3. Asynchronous Initialization
Heavy blocking tasks inside `initialize()` or `performLoad()` will stall the plugin lifecycle. All heavy lifting should be delegated to coroutines scoped to the `PluginContext`.

> **Migration Plan:** Plugin initialization methods (`initialize()` and `performLoad()`) are now strictly sequential. If your plugin spawned a heavy blocking task directly inside `initialize()`, it will block subsequent reload attempts. Offload heavy work to coroutines rather than blocking the initialization thread.

---

## How to Sign a Plugin JAR

To distribute a plugin securely, its JAR file must be cryptographically signed. `PluginSecurity.verify()` strictly verifies the signatures of all entries inside the JAR, including `META-INF/MANIFEST.MF`.

> **Migration Plan (Signed Manifests Requirement):** Older or custom-built test plugins signed without signing the manifest file itself fail to load at runtime. Ensure your signing tool (e.g., `jarsigner`) signs the entire archive, including `META-INF/MANIFEST.MF`.

### Verification Rules Enforced at Runtime
The JVM verifier (`PluginSecurity.jvm.kt`) enforces all of the following:
1. **Top-level `META-INF/` signature files only:** Only paired signature files matching `^META-INF/([^/\\.][^/\\]*)\.(SF|RSA|DSA|EC)$` (case-insensitive) are exempt from entry signing. Nested paths (e.g., `META-INF/sub/data.RSA`), leading-dot names, `..`, empty files, and signature files larger than 10 MiB are rejected.
2. **Paired `.SF` and block files:** Every `.SF` file must contain a valid `Signature-Version` header and pair 1-to-1 with a matching `.RSA`, `.DSA`, or `.EC` signature block file.
3. **Full entry signing & trusted signer match:** Every non-directory, non-signature entry (including `META-INF/MANIFEST.MF`) must be signed, and the number of top-level signature pairs must match the number of verified trusted signers on `META-INF/MANIFEST.MF`. Public keys are compared in constant time (`MessageDigest.isEqual`).
4. **Duplicate & directory checks:** Duplicate entry names, case-variant duplicate `META-INF/` entries, and directory entries with non-zero size or bytes are rejected.
5. **TOCTOU-resistant staging:** `PluginSecurity.stageVerifiedReadOnlyJar()` copies the JAR into a private read-only staging directory, verifies the signature on the staged copy, re-checks its SHA-256 digest before and after verification, and loads classes from the verified staged copy (cleaned up on shutdown).

### Step 1: Generate a Keystore
If you do not already have a Java Keystore, generate one using `keytool`. Supported signing key algorithms are **RSA**, **EC** (ECDSA), and **Ed25519** / **EdDSA**.

```bash
# RSA example
keytool -genkeypair -alias plugin-key -keyalg RSA -keysize 2048 -validity 3650 -keystore plugin-keystore.jks

# EC example (alternative)
keytool -genkeypair -alias plugin-key -keyalg EC -groupname secp256r1 -validity 3650 -keystore plugin-keystore.jks
```

### Step 2: Sign the JAR File
Sign the compiled plugin JAR using `jarsigner` with strong cryptographic algorithms matching your key type:

```bash
# RSA key
jarsigner -keystore plugin-keystore.jks -sigalg SHA256withRSA -digestalg SHA-256 my-plugin.jar plugin-key

# EC key
jarsigner -keystore plugin-keystore.jks -sigalg SHA256withECDSA -digestalg SHA-256 my-plugin.jar plugin-key
```

### Step 3: Verify the Signature (Optional but Recommended)
```bash
jarsigner -verify -verbose -certs my-plugin.jar
```
*If successful, you should see `jar verified.`*

### Step 4: Export the Public Key for the Host
`PluginSecurity` accepts **both** formats for JAR verification (`verify()` / `stageVerifiedReadOnlyJar()`) and detached signatures (`verifyDetached()`):

1. **X.509 Certificate** (PEM block with `-----BEGIN CERTIFICATE-----` / `-----END CERTIFICATE-----` or raw Base64 DER certificate bytes)
2. **Raw SubjectPublicKeyInfo (SPKI) Public Key** (PEM block with `-----BEGIN PUBLIC KEY-----` / `-----END PUBLIC KEY-----` or raw Base64 DER SPKI bytes) for **RSA**, **EC**, and **Ed25519** / **EdDSA**

Whitespace and PEM header/footer armor are automatically stripped during decoding, so either the full PEM text or the single-line Base64 body can be provided in the repository's `signPublicKey` field.

#### Option A: Export an X.509 Certificate (PEM / `keytool`)
```bash
keytool -exportcert -alias plugin-key -keystore plugin-keystore.jks -rfc -file plugin.pem
```

#### Option B: Export a Raw SPKI Public Key (RSA, EC, or Ed25519)
```bash
# Extract SPKI public key from an exported X.509 certificate
openssl x509 -in plugin.pem -pubkey -noout -out plugin-spki.pem

# Or export SPKI directly from an RSA/EC/Ed25519 private key
openssl pkey -in private.pem -pubout -out plugin-spki.pem
```

### Detached Signature Algorithms
When verifying repository index metadata (`PluginSecurity.verifyDetached()`), the algorithm is selected automatically from the decoded public key:
* **RSA:** `SHA256withRSA`
* **EC / ECDSA:** `SHA256withECDSA`
* **Ed25519:** `Ed25519`
* **Ed448 / EdDSA:** `Ed448` / `EdDSA`
