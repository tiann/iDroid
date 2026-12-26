<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# iPhone backups on Android

Open **Settings → Device → Backup and restore** with an installed iPhone selected.
This experimental feature saves iPhone data and installed apps. Firmware, Android
settings and shared Android folders are excluded.

**Restore requires the original iDroid installation and the same iOS build.**
Reinstalling iDroid or clearing its app data prevents restore. Keychain items may
be lost even on the same installation. Keep independent copies of important files.

Save your work and close iPhone files in Android apps. Creating a backup, restoring
and switching data shut down iOS. Keep Settings open until each operation finishes.

1. **Create backup**. Choose a writable folder outside iDroid in the Android file
   picker. Enter a unique passphrase of at least 12 characters twice. A forgotten
   passphrase cannot be recovered. Discard any incomplete export.
2. **Verify backup**. Select the new file and enter its passphrase. Verification
   checks integrity and the iOS build. It cannot confirm that this installation
   can restore the file or that the restored iPhone will boot.
3. **Restore backup**. Select a trusted backup created here and enter its passphrase.
   Allow space for both copies. Open iDroid and check the restored data.
4. **Switch data** exchanges the active and saved copies. Switch again to undo.
5. **Delete saved data** permanently removes the inactive copy and makes Restore
   available again. Check the active copy first. Exported files are unchanged.

If a restore or deletion stops partway through, reopen **Backup and restore**.
Choose **Remove temporary data** to reclaim the space. This only removes
unpublished work. It keeps both the active and saved copies.

An interrupted switch may already have completed. If iDroid cannot confirm
the outcome, both copies are kept. Start iOS and identify the active copy
before switching again or deleting either copy.
