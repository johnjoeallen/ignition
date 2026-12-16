# Secret and key rotation runbook

2026-12-16

## Purpose and when to rotate

This runbook describes how to rotate application secrets safely when the value protects data that is already stored. It covers encryption keys, hashing peppers and moving secrets out of environment variables.

Rotate on a schedule, and immediately after any of these events:

- a secret appears in a log, ticket, chat, screenshot or repository;
- someone with access leaves the team or a device is lost;
- a backup, database dump or host that holds the secret may have been exposed;
- a dependency or service that handled the secret is compromised.

A secret is usually only dangerous together with the data it protects (a key with its ciphertext, a pepper with its hashes), so judge urgency by whether both could have leaked.

## Inventory: what each secret protects

Before changing anything, list every secret and answer the same questions for each one.

| Question | Why it matters |
| --- | --- |
| Where is it used (code, config, jobs)? | Finds every consumer that must change |
| What does it protect: stored ciphertext, hashes, signed sessions or tokens, or an outbound credential? | Decides the rotation method |
| Where is the protected data stored (table, column, file)? | Sizes the migration |
| What happens on a failed decrypt or verify? | Shows whether a mistake fails loudly or silently |
| Can the old and new values coexist? | If not, a code change must come first |

A value that only signs short-lived sessions can be swapped with a brief overlap window. A value that encrypts stored data or is mixed into stored hashes needs the versioned approach below.

## Rotating an encryption key

Use versioned keys and a re-encrypt job, so the old and new keys coexist until every record has moved.

1. Prefix each ciphertext with a key ID (`v1:`, `v2:`) and treat existing records as `v1`.
2. Load a keyring holding the current key and the previous key. Encrypt with the current key; decrypt with whichever key the ID names.
3. Write an idempotent re-encrypt job that rewrites each record under the current key in small transactions. Log counts only, never values.
4. Roll out in order: back up the database, generate the new key on the host, deploy the code with both keys loaded, run the job, confirm no records remain on the old ID, then remove the old key.

Generate keys with a cryptographically secure source (for example `openssl rand -base64 32`) and write them to files with `printf '%s'`, owner-only permissions, so no trailing newline or world-readable file is left behind.

## Rotating a hashing pepper

Stored hashes cannot be recomputed without the plaintext, so the old and new peppers must coexist while hashes move over.

1. Store a pepper version alongside each hash and verify against the version on the record.
2. Load peppers by version: the current one and the previous one.
3. Choose a migration method:
    - Lazy rehash: when a secret next verifies against the old pepper, rewrite the hash under the new one. After a cutoff date, remaining records must be reset.
    - Wrapping: store `HMAC(newPepper, oldHash)` for every record and mark it wrapped. This migrates everything at once, and an attacker with only the old pepper still cannot test guesses.
    - Regenerate: if the hashed values are random high-entropy tokens, issue new tokens and skip the migration.
4. Set a cutoff date, notify anyone affected by a reset, then remove the previous pepper.

## Keeping secrets out of environment variables

Environment variables leak through container inspection output, `/proc/<pid>/environ`, child processes, crash dumps and diagnostic endpoints. Mounted secret files are exposed far less often.

- Keep secret files in a root-only directory outside any source repository, with owner-only read permissions.
- Mount each one read-only into the container (for example under `/run/secrets`) and have the application read the file, falling back to the old variable only during migration.
- Give files a safe default: an empty value should make the application refuse to start outside development, not fall back to a known password.
- Remove the plaintext variables from compose files, env files and examples once the files are in use.
- Remember the limit: anything that can reach the container runtime socket can still read mounted files. Files remove accidental exposure, not a compromised runtime.

## Checklist

Ship the code first; it changes nothing until new values are supplied. Then rotate.

- [ ] Inventory complete: every use of each secret written down
- [ ] Code: key ID prefix and keyring decrypt, with tests (round trip, mixed versions, wrong key)
- [ ] Code: pepper version stored per hash, verify by version, with tests
- [ ] Code: idempotent re-encrypt job
- [ ] Code: startup check that fails on a blank secret outside development
- [ ] Database backup taken and stored off the host
- [ ] New values generated on the host, never pasted into chat, tickets or logs
- [ ] Configuration switched to secret files, plaintext variables removed
- [ ] Deployed, re-encrypt job run, zero records left on the old key
- [ ] Pepper cutoff date passed, old pepper removed
- [ ] Previous-key files and secret entries deleted
- [ ] Pre-rotation backup deleted (it holds old-key ciphertext and old hashes)

## Verification and rollback

Verify before deleting anything old.

- A count of records still on the old key ID returns 0.
- The application is healthy, and a feature that exercises each secret works: decrypting a stored value, and a login or token check that uses the pepper.
- Container inspection output and process environments show no secret values.
- The old values appear in no configuration file, example file, backup note or script.

Rollback is safe at any point before the previous key and pepper are removed, because every record carries its key or pepper version. If the re-encrypt job stops partway, rerun it: it is idempotent. Keep the pre-rotation backup until verification passes, then delete it.
