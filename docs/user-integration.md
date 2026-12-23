# Storage → User integration guide

For the developer wiring User Service to Storage. Everything here reflects the
current code on `sprint3/storage-integration-readiness`; no User code or
configuration is changed by this document.

---

## 1. What Storage offers

| Item | Value |
|---|---|
| Transport | gRPC only. There is **no HTTP API** and no REST contract. |
| Service | `vigo.storage.v1.StorageService` |
| Proto | `api-contracts/grpc/storage.proto` |
| Maven artifact | `ir.vigoapp.contracts:storage-grpc-contract:1.0.0` |
| Default port | `9090` |
| Default bind | `127.0.0.1` (must be a private interface in any shared environment) |

### RPCs

| RPC | Use |
|---|---|
| `UploadFile` | client-streaming: one `UploadMetadata`, then `bytes chunk` |
| `GetFileMetadata` | metadata by `file_id` |
| `GetPublicUrl` | stable URL, PUBLIC files only |
| `CreatePrivateDownloadUrl` | short-lived URL, PRIVATE files only |
| `DownloadFile` | server-streaming bytes, PRIVATE files, when signing is unavailable |
| `DeleteFile` | owner-checked soft delete |

### Who authorizes what

- **User** decides whether a user may read a document (ownership, subscription,
  admin role). Storage never evaluates business rules.
- **Storage** enforces only what it can prove: the caller's service identity, the
  file's existence, and its visibility.

---

## 2. Uploading an athlete program

```
UploadFileRequest #1: metadata { original_filename, content_type,
                                 visibility = FILE_VISIBILITY_PRIVATE,
                                 purpose    = FILE_PURPOSE_ATHLETE_PROGRAM,
                                 owner_user_id = <coach numeric id> }
UploadFileRequest #2..n: chunk = <bytes>
```

Rules enforced by Storage:

- `owner_user_id` must be positive. Use the **coach's** account id, taken from the
  authenticated principal — never from a request body.
- `original_filename` must be non-empty; the extension must be one of
  `pdf png jpg jpeg docx xlsx txt`, and the **content must match** the extension.
- Maximum size is 20 MiB. Exceeding it returns `RESOURCE_EXHAUSTED`.
- Bytes are staged and validated before anything reaches the backend.

The response is a `FileMetadata` with `file_id`, `owner_user_id`, `visibility`,
`purpose`, `status`, `original_filename`, `content_type`, `size_bytes`,
`checksum_sha256`, `created_at`, `updated_at`. **`public_url` is absent for a
PRIVATE file** — the field is only populated for PUBLIC files.

Store `file_id` in your business entity. Use it for all Storage RPCs.

### Public profile images

For an active PUBLIC file, `UploadFile` and `GetFileMetadata` return the same
absolute `public_url` as `GetPublicUrl(file_id).url`. Pass this URL directly to
the frontend. Storage appends `/public/{object_key}` to the bucket or CDN root.
New keys have the form `<32-char-hex-token>/<original_filename>` so the stored
object and public URL keep the user's filename and extension (path segments are
percent-encoded in URLs). Legacy 32-character hex keys remain readable.
The UUID in `file_id` stays unchanged, including for existing uploads.

For the path-style ParsPack bucket, configure the Storage container with

```dotenv
STORAGE_PUBLIC_BASE_URL=https://c780207.parspack.net/c780207
```

Omit the `/public` suffix. A missing or invalid HTTP(S) base causes PUBLIC
uploads and URL lookups to fail with `FAILED_PRECONDITION`. PRIVATE files
continue to use the existing download flow without this setting.

The URL does not grant access. Allow anonymous `s3:GetObject` only on
`arn:aws:s3:::c780207/public/*`. Keep bucket listing and writes restricted.
Check for broader grants in the bucket policy, object ACLs and CDN rules.
Never expose the filesystem backend's shared objects directory.

Verify with existing objects and no credentials. Use the exact returned public
URL and an unsigned URL for a known private object on the same bucket.

```sh
curl -sSI "$PUBLIC_URL"               # Expect 200
curl -sSI "$UNSIGNED_PRIVATE_URL"     # Expect access denied
curl -sSI "$STORAGE_PUBLIC_BASE_URL"  # Expect access denied for bucket listing
```

A denied bucket listing alone does not verify object permissions.

---

## 3. Getting a temporary download URL

```
CreatePrivateDownloadUrlRequest { file_id, ttl_seconds (0 = server default) }
→ PrivateDownloadUrlResponse { file_id, url, expires_at }
```

- Only PRIVATE files: a PUBLIC file returns `FAILED_PRECONDITION`.
- Only after **you** have authorized the requesting user.
- Default lifetime 15 minutes (`storage.presign-ttl`), hard ceiling 60 minutes
  (`storage.presign-max-ttl`). A larger request is clamped, not rejected.
- The URL is a capability, not a permanent link. Request a new one for each new
  access; do not cache it past `expires_at`.

### Backend dependency — read this

| `storage.backend` | Temporary URL | What User must do |
|---|---|---|
| `s3` (ParsPack) | **Supported**, presigned SigV4 URL | Return `url` to the client |
| `filesystem` (default) | **Not supported** — returns `UNIMPLEMENTED` | Use `DownloadFile` and stream bytes through your own authenticated endpoint |

The filesystem adapter cannot sign URLs by design: signing would require Storage
to expose an HTTP surface, which this sprint explicitly removed. The integration
should therefore run with `STORAGE_BACKEND=s3` when the client needs a direct URL.
Your `StorageClient.download()` fallback is the correct path for local runs.

---

## 4. mTLS requirements

### Current state

- Server-side TLS: **enabled by default**. Startup fails closed if certificates
  are missing.
- Client certificate authentication: **required** (`ClientAuth.REQUIRE`).
- Mutual TLS is genuinely enforced: the server validates the client chain against
  the configured trust certificate, checks the certificate validity window, and
  then requires an **exact URI SAN** match.
- Certificate format: PEM (`.crt`/`.pem` with a PEM private key).
- Hostname verification: not used. Identity is established by the URI SAN, not the
  DNS name.

### How Storage validates your certificate

1. The TLS handshake must present a client certificate signed by the CA in
   `storage.grpc.trust-certificate`.
2. `certificate.checkValidity()` — an expired or not-yet-valid certificate is
   rejected.
3. The certificate must contain a URI SAN that **exactly equals**
   `storage.grpc.caller-identity`, for example
   `spiffe://vigo.local/service/user`.
4. Anything else returns `PERMISSION_DENIED: Trusted service identity required`.

A CN is never consulted. A wildcard or prefix match is not supported.

### Development exception

`storage.grpc.dev-plaintext-enabled=true` disables TLS **and** the identity check.
It is refused unless the `dev` profile is active, so it cannot be enabled by
accident in production. Never use it outside a local machine.

### Configuration properties

| Property | Env variable | Required | Format | Example placeholder |
|---|---|---|---|---|
| `storage.grpc.port` | `STORAGE_GRPC_PORT` | no (default `9090`) | integer 1–65535 | `9090` |
| `storage.grpc.bind-address` | `STORAGE_GRPC_BIND_ADDRESS` | no (default `127.0.0.1`) | IP or host | `0.0.0.0` inside a private network |
| `storage.grpc.certificate` | `STORAGE_GRPC_TLS_CERTIFICATE` | **yes** (TLS mode) | path to server cert | `/run/secrets/storage.crt` |
| `storage.grpc.private-key` | `STORAGE_GRPC_TLS_PRIVATE_KEY` | **yes** (TLS mode) | path to server key | `/run/secrets/storage.key` |
| `storage.grpc.trust-certificate` | `STORAGE_GRPC_TLS_TRUST_CERTIFICATE` | **yes** (TLS mode) | path to CA bundle | `/run/secrets/service-ca.crt` |
| `storage.grpc.caller-identity` | `STORAGE_GRPC_CALLER_IDENTITY` | **yes** (TLS mode) | URI SAN string | `spiffe://vigo.local/service/user` |
| `storage.grpc.dev-plaintext-enabled` | `STORAGE_GRPC_DEV_PLAINTEXT` | no (default `false`) | boolean | `false` |
| `storage.presign-ttl` | `STORAGE_PRESIGN_TTL` | no (default `PT15M`) | ISO-8601 duration | `PT15M` |
| `storage.presign-max-ttl` | `STORAGE_PRESIGN_MAX_TTL` | no (default `PT1H`) | ISO-8601 duration | `PT1H` |
| `storage.public-base-url` | `STORAGE_PUBLIC_BASE_URL` | for PUBLIC files | absolute bucket or CDN root | `https://cdn.example.com` |

Secrets are file paths, not inline content. Never commit certificates or keys.

### What User must present

- A client certificate issued by the **same CA** Storage trusts.
- A URI SAN exactly equal to Storage's `storage.grpc.caller-identity`.
- Client auth EKU (`clientAuth`) on the certificate.
- A certificate that is currently valid; renew before expiry — there is no hot
  reload, Storage reads the files at startup.

---

## 5. User integration checklist

- [ ] Add the `storage-grpc-contract:1.0.0` dependency.
- [ ] Configure host and port (`STORAGE_GRPC_HOST`, `STORAGE_GRPC_PORT`).
- [ ] Disable plaintext in every shared environment.
- [ ] Load the client certificate, its key, and the CA bundle that signed the
      Storage server certificate.
- [ ] Ensure the client certificate carries the exact URI SAN Storage expects.
- [ ] Verify the server certificate against that CA — do not trust all certificates.
- [ ] Set a per-call deadline; Storage does not retry on your behalf.
- [ ] Authorize the user **before** calling `CreatePrivateDownloadUrl`.
- [ ] Handle `UNIMPLEMENTED` from `CreatePrivateDownloadUrl` by falling back to
      `DownloadFile`.
- [ ] Handle `FAILED_PRECONDITION` (wrong visibility), `NOT_FOUND`, and
      `RESOURCE_EXHAUSTED` (size limit) without leaking internal detail.
- [ ] Never log file bytes, presigned URLs, or certificate material.
- [ ] Store only `file_id` references in User's database.

---

## 6. Known limitations

1. **Filesystem backend cannot presign.** Use S3 for direct URLs, or stream via
   `DownloadFile`.
2. **No certificate hot reload.** Replacing certificates requires a restart.
3. **No object-level per-user ACL inside Storage.** Storage records ownership and
   explicit grants, but the decision to hand out a capability belongs to User.
4. **Docker-based Kafka tests were not executed** in this environment; the
   outbox path is verified up to the database row, not against a live broker.
