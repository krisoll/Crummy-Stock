# Multi-device sync

CrummyStock can keep a main shop and one or more branches on the same stock. Sync is optional and
manual: nothing is uploaded until you press **Sync now**.

## Set up

1. Choose a hub:
   - **GitHub repository** — create a private repository and a fine-grained token with
     **Contents: read and write** on it. Enter the owner/repository, branch, and token. An
     empty repository is fine: the first Main sync creates the hub branch.
   - **Shared folder** — pick a folder on storage both devices can reach (a synced cloud folder,
     network share, or SD card). The folder must be writable on every device that uses it.
2. On the main phone, open **Config → Sync between devices**, enable sync, choose **Main
   inventory**, give the location and device a name, and save.
3. On each branch phone, enable sync with the same hub, choose **Branch**, and give it its own
   location name. The main phone sees the branch's stock and sales.
4. Press **Sync now** on each device. The optional "ask to sync when the app opens" prompt asks
   first and never uploads by itself.

## Roles

- **Main inventory** owns products, prices, categories, promotions, materials, and photos.
- **Branch** owns its own stock counts and sales. Catalogue edits made on a branch are kept as
  requests; main applies or discards them.

Stock is tracked per location. A sale on a branch reduces that branch's stock; the consolidated
per-location view is shown to main.

## What travels

- Product catalogue, categories, tags, promotions, providers, materials, purchase entries, and
  product recipes.
- Sales and their line items.
- Per-location stock events.
- Pending catalogue requests from branches.
- Product photos, by content hash, when **Sync product photos** is on.

Records carry a uuid, a timestamp, and a revision sequence. The sequence is the merge authority,
so a merge never depends on the phone's clock or on local integer ids.

## Security and privacy

- The GitHub token is stored in a separate private preference file, never in the app's JSON/ZIP
  backups, and excluded from Android cloud backup and device transfer.
- GitHub sync uses HTTPS. A shared folder is only as private as the storage permissions on that
  folder.
- The app talks directly to GitHub or to the folder you chose. There is no CrummyStock server.
- Use a **private** repository. Anyone who can read the repository can read the shop data in it.

## Troubleshooting

- The first device to sync must be Main. A device joining an existing hub is treated as a
  Branch, even if its saved role still says Main; the hub's main location is authoritative.
- An empty GitHub repository is bootstrapped by the first Main sync. A sub cannot bootstrap
  one; it must wait for Main to sync first.
- “The hub changed while pushing” means another device committed first and the app is
  retrying. Wait for the other sync to finish and press **Sync now** again. The app retries up
  to six times with a short backoff.
- If it still fails after that, the hub branch is usually protected or requires pull
  requests/signed commits. Use an unprotected private repository and branch for the hub.

## Removing sync

- **Forget hub** on a device removes its local sync configuration and token; it does not delete the
  hub.
- Deleting the repository, its branch/files, or the shared folder deletes the synchronized copy.
  Uninstalling the app does not do that for you.
