<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Offline iPhone Data archives

Use `scripts/build-fwprep.sh host` to build the commands. Stop the guest and close
files opened by Android or a host editor. Keep the guest, installer and other writers
stopped until the command exits. Use a trusted root on a private filesystem without
bind mounts. There is no snapshot or writer lock in the CLI.

The archive contains `private/var`, including personal files, installed apps and
the guest identity. Firmware, shared Android folders and the installation's
Keychain master key stay outside it. Use a backup with the original installation.
It cannot recover installation-bound Keychain items after a reinstall. Keep an
independent copy of important files.

## Try it on a disposable root

Use a strong, unique passphrase. The worker reads it as one line from stdin.
Losing the passphrase means losing access to the archive. This Bash example
allows 32 GiB of logical file content and keeps outputs outside the guest root.

```bash
guest=/path/to/offline/root
work=$(mktemp -d)
budget=34359738368
read -rs -p 'Backup passphrase: ' password
printf '\n'
run_backup() {
    printf '%s\n' "$password" | build/host/fwprep backup "$@" \
        -root "$guest" -archive "$work/iphone.age"
}
run_backup export &&
    run_backup verify -max-bytes "$budget" &&
    run_backup stage -parent "$work" -max-bytes "$budget"
unset password
```

- **Export** creates a new file exclusively. A normal failure removes the
  partial output. Discard any file left by an interrupted export.
- **Verify** checks the authenticated stream, installed firmware build, archive
  structure and byte budget. It does not check available storage, filesystem
  features, installation identity or bootability.
- **Stage** repeats those checks and writes a new private directory inside the
  supplied parent. It prints the directory on success. Its `data/` child holds
  decrypted files. Protect them and remove them after testing. No command here
  replaces active data.

With `-archive -`, export writes ciphertext to stdout. Verify and stage read the
archive immediately after the passphrase line on stdin. Only use trusted backups.

## Format and limits

The age passphrase recipient encrypts a PAX tar stream. The first entry,
`idroid-data-v1`, holds the firmware build. Files and directories under `data`
retain their user attributes. Names with `=` use an `IDROID.xattr64.` PAX key
with the unpadded base64 name. Other names use `SCHILY.xattr.`. Hard links to
files and symbolic links must remain hard links. Guest symbolic
links are stored as text and may be absolute. Never follow them on the host.
The walker skips sockets and named pipes, which the guest recreates at runtime.
The reader limits the tree to one million entries and 128 MiB of member names.

Allow room for the archive, the full staged copy and filesystem metadata.
Sparse files expand to their logical size. Use a filesystem that supports
`user.*` attributes and the links in the backup.
