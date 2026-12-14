# Multi-device sync

CrummyStock can keep every device on one shared stock pool while the Main device owns the
catalogue. Sync is optional and manual: nothing is uploaded until you press **Sync now**.

## Set up

1. Choose a hub:
   - **GitHub repository** — create a private repository and a fine-grained token with
     **Contents: read and write** on it. Enter the owner/repository, branch, and token. An
     empty repository is fine: the first sync creates the hub and that device becomes Main.
   - **Shared folder** — pick a folder on storage both devices can reach (a synced cloud folder,
     network share, or SD card). The folder must be writable on every device that uses it.
2. On the first phone, open **Config → Sync between devices**, enable sync, and give the
   device a name. If the hub is empty this first sync becomes the Main device automatically and
   pushes the full local state; if the hub already exists, the hub's main location decides the
   role.
3. On each branch phone, enable sync with the same hub, choose **Branch**, and give it its own
   name. Every device sells, counts and restocks the same shared quantity.
4. Press **Sync now** on each device. The optional "ask to sync when the app opens" prompt asks
   first and never uploads by itself.

## Roles

- **Main device** owns products, prices, categories, promotions, materials, and photos.
- **Branch device** shares the same stock pool and can sell, count and restock. Catalogue edits
  made on a branch are kept as requests; Main applies or discards them.

There is one stock pool per hub. Quantity is not tracked per location: every device reads and
writes the same shared number, so a sale on one phone is immediately part of the stock every other
phone sees after its next sync.

## Shared stock

The quantity on a product is a materialised cache. The authority is an append-only ledger of
`stockEvent` records, one per movement (sale, restock, refund, stocktake, delete, opening balance).
Each event has a uuid and is applied exactly once, so a retried revision cannot double a sale.

- Sales, refunds, restocks and deletes are **deltas**. Two offline phones that each sell one unit
  both subtract one when they merge.
- A **stocktake** is an absolute correction expressed as the delta from the count the user started
  with. It carries the revision it was based on. If another device changed the same product after
  that point, the count is not applied; the event is flagged and the Inventory and Sync screens ask
  for a recount. A count based on old data cannot silently overwrite a newer sale.
- Quantity can go negative. Selling the last unit after a warning is allowed, and the product shows
  **Oversold** in Inventory until it is restocked. This keeps the ledger honest when two phones sell
  the same last unit offline.
- Opening balances are written once, lazily, for stock that predates the ledger. A backup includes
  the ledger, so restoring one does not invent a new history for products it already covers.

### Joining a hub

A device with no stock history adopts the hub's pool automatically and starts from the shared
quantity. A device that already has local events from a different pool is asked to either **add**
its local quantity to the hub's pool or **replace** it with the hub's quantity; cancel leaves the
link untouched. The prompt appears on the Sync screen, and the same three choices exist in the web
companion.

### Upgrading a version 2 hub

A hub written by an older app has per-location counts and no pool id. The Main device converts it on
its next sync: it sums the hub's location rows, substitutes its own live count so an unsynced sale
is not lost, writes one migration event per product, and publishes hub version 3. A branch joining
afterwards records only the difference between its live count and the row Main already summed, so
its unsynced movements survive too.

Version 2 of the web companion cannot read a version 3 hub and refuses it before changing any data.
Update the web app together with the phones; the error is intentional, not corruption.

## What travels

- Product catalogue, categories, tags, promotions, providers, materials, purchase entries, and
  product recipes.
- Sales and their line items.
- The shared-stock ledger (`stockEvent` records). Stocktakes also carry their base revision.
- Pending catalogue requests from branches.
- Product photos, by content hash, when **Sync product photos** is on.

Records carry a uuid, a timestamp, and a revision sequence. The sequence is the merge authority,
so a merge never depends on the phone's clock or on local integer ids.

### Duplicate names and barcodes

The wire identifies every record by uuid, but the local database additionally requires category,
tag, provider and material names to be unique, and product barcodes to be unique. Two devices can
create “Drinks” or the same barcode independently, so a valid hub can contain records that Room
cannot store twice under different uuids.

The app resolves that during the merge instead of letting SQLite abort the sync:

- if a local row already has the hub record's uuid, the hub record is applied to it;
- otherwise a local row with the same name or barcode adopts the hub uuid, so products, tags,
  purchases and promos that point at it by local id keep their link;
- extra hub records with the same key are mapped to the surviving row's local id, so references
  by their uuid still resolve, rather than failing the whole merge;
- duplicate purchase lines and recipe lines are folded into one row for the local unique pair.

The web companion also refuses to create a second category or tag with an existing name. Renaming
a record never changes its uuid, so two devices converge on the same identity even when the merge
had to adopt one.

## Status badge

The Inventory, Sync and Config screens show a colour-coded icon for the current state. On
Inventory it sits above the stock summary and opens the Sync panel when tapped:

- **Green check** — the last sync succeeded and nothing local is waiting.
- **Amber upload** — local changes have not reached the hub yet.
- **Amber clock** — the last success is more than 24 hours old; check for changes.
- **Blue spinning sync** — a sync is in progress.
- **Red error** — the last attempt failed; the message below it says why.
- **Grey cloud-off** — this device has never synced, or sync is off.
- **Amber gear** — sync is on but the hub is not configured yet.

The web companion shows the same states on its Inventory screen and in its Sync panel. The badge
only claims “up to date” from local facts; it never polls the hub in the background.

## Security and privacy

- The GitHub token is stored in a separate private preference file, never in the app's JSON/ZIP
  backups, and excluded from Android cloud backup and device transfer.
- GitHub sync uses HTTPS. A shared folder is only as private as the storage permissions on that
  folder.
- The app talks directly to GitHub or to the folder you chose. There is no CrummyStock server.
- Use a **private** repository. Anyone who can read the repository can read the shop data in it.

## Troubleshooting

- The first device to sync an empty hub becomes Main automatically and pushes its full local
  state. A device joining an existing hub is treated as a Branch, even if its saved role still
  says Main; the hub's main location is authoritative. For a clean setup, sync the intended
  Main device first.
- An empty GitHub repository is bootstrapped by that first sync. A sub cannot bootstrap one;
  it must wait for Main to sync first.
- “The hub changed while pushing” means another device committed first and the app is
  retrying. Wait for the other sync to finish and press **Sync now** again. The app retries up
  to six times with a short backoff.
- If it still fails after that, the hub branch is usually protected or requires pull
  requests/signed commits. Use an unprotected private repository and branch for the hub.
- **“This device has local stock. Choose how to join the shared pool”** means this device has its
  own ledger from another hub. Choose Add or Replace on the Sync screen; cancel leaves the link
  alone and changes nothing.
- **A count needs a recount** means a stocktake was based on an older revision and a newer sale or
  restock already changed the product. Count the shelf again; the rejected count was never applied.
- **A hub was written by a newer version** is the old app refusing a shared-stock hub. Update the
  app (and the web companion, if that is what shows it) instead of deleting hub files.

## Removing sync

- **Forget hub** on a device removes its local sync configuration and token; it does not delete the
  hub.
- Deleting the repository, its branch/files, or the shared folder deletes the synchronized copy.
  Uninstalling the app does not do that for you.
