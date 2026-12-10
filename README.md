# Lootlette

A RuneLite plugin that turns every drop into a slot machine. The moment a monster dies — or a Sailing
creature is harvested — a reel spins over the spot and lands on what you actually got: a single slot per
kill that settles on your rarest drop (so a unique always beats a normal drop), or on **Nothing** when
nothing notable dropped, each cell tinted by the item's drop rarity.

## How it works

- **Kills:** the instant a monster's HP hits zero, a reel starts free-spinning over its tile; when the
  loot resolves it settles on what dropped.
- **Sailing harvests:** harvestable creatures aren't killed, they're netted, so they deliver loot through
  the game's server loot event (`ServerNpcLoot`) instead of a death. Lootlette handles those too — the
  reel spins while you harvest (even at a distance) and lands on the yield.
- **Raids reward chests:** Chambers of Xeric, Theatre of Blood and Tombs of Amascut roll off the chest
  loot (shown on the horizontal reel, since there's no tile to anchor to).
- **Moons of Peril:** opening the Lunar Chest rolls its reward table over your tile.
- **One slot per kill.** Each NPC kill shows a single reel that lands on the rarest item you received — a
  unique always wins the slot over a normal drop. If nothing notable dropped, it lands on a grey
  **Nothing** symbol. (Raids reward chests are the exception: a purple chest can show several reels, one
  per unique.)
- **Pets get their own reel.** A pet is rolled separately from the main table in-game, so on a kill where
  you actually receive one it spins an extra dedicated reel that lands on the pet.
- **Always-drops are ignored** — guaranteed drops (bones, ashes, etc., rarity `Always`) don't take a
  reel and aren't counted as a roll.
- Each cell is tinted by the item's **drop rarity** (see below); the reel pool of "possible items" is the
  monster's full drop table.

## Which monsters spin

The default **Spin for** setting is **All monsters**: every kill with a drop table spins. Switch it to
**Bosses and unique-dropping monsters** to filter by source instead. That filters the source, not the item
you received: an eligible boss still spins on an ordinary drop or a miss, while ordinary Karamja monkeys,
chickens and cows do not qualify just because they have a drop table.

Eligibility combines the game's collection-log item definitions with the bundled wiki unique/pet tags.
The definitions are read from the game cache; you do not need to open or sync your collection log,
and this does not depend on which items you personally have obtained. The log supplies item IDs,
which are matched against each monster's own drop table. Bulk tracked resources, shared rare-drop-table
rows and clue-scroll access do not qualify an ordinary source by default.

- **Only my include list** spins only for the comma-separated names in **Always include NPCs**.
- **Always include NPCs** also adds exceptions to the bosses-and-uniques mode. Names ignore case; `*` is a wildcard
  (for example, `Revenant*`).
- **Include shared drops** lets clues and shared rare-drop-table items qualify ordinary monsters.
- **Right-click ignore** continues to exclude NPCs in every mode, even when explicitly included.
- **Raid reward spins** independently controls supported CoX, ToB and ToA reward spins, including
  anticipation. Raid room NPCs remain suppressed. Doom of Mokhaiotl is a boss reward source and follows
  the monster filter rather than this raid toggle.

Changing these settings also removes already-running reels that are no longer eligible. New or
unrecognised content still depends on having a usable drop table; add an include exception or enable
the existing live wiki fallback when necessary. This is a meaningful-source filter, not an exact list
of NPCs with their own named collection-log page and not a filter for only missing log slots.

## Display

- **Vertical reels** (default) render in a cluster over the tile where the loot came from.
- **Horizontal reel** (optional) shows a single CS:GO case-opening style strip fixed at the top centre of
  the screen instead. Raids chests always use this mode.
- **Slot size** scales both the reel cells and the item icons.

## Drop-table data

Drop tables ship **bundled** with the plugin (`drops.json.gz`, a trimmed snapshot of the entire OSRS Wiki
`dropsline` bucket — ~2,000 monsters, ~210 KB gzipped). That means full reels — every possible drop, roll
counts, always-drop filtering, rarity colours and `Nothing` results — work out of the box with **no
network request**. The snapshot also flags shared rare/gem/mega drop-table rows (see *Hide rare drop
table*) and bundles an in-game id for every dropped item, so untradeable drops (pets, clue scrolls, boss
uniques) render in the reel even though RuneLite's item search only knows GE-tradeable items.

Regenerate the snapshot from the wiki any time with `node scripts/scrape-drops.mjs`, then commit the
updated `drops.json.gz`. Re-run it when the game adds new content. To re-apply just the rare-drop-table
flags and item-id map to the existing snapshot without a full re-scrape, run `node scripts/enrich.mjs`.

For monsters **not** in the snapshot, turn on **Live wiki fallback** to fetch their table from the OSRS
Wiki on demand (off by default — it sends your IP to a third-party server). With both the snapshot miss
and the fallback off, the plugin still spins, using only drops you've already seen this session (no roll
counts, always-drop filtering, rarity colours or Nothing results).

## Config

| Setting | Default | Notes |
|---|---|---|
| Spin for | All monsters | Or filter to bosses and unique-dropping monsters (by potential uniques; does not require a unique on the current kill), or only your include list. |
| Include shared drops | off | Let clues and shared rare-drop-table items qualify ordinary sources. |
| Always include NPCs | empty | Comma-separated names; `*` wildcard. Ignore takes precedence. |
| Raid reward spins | on | Independently control supported CoX, ToB and ToA chest rewards. |
| Settle time (ms) | 800 | How quickly the reels settle on the result once the loot resolves. |
| Spin speed | 14 | How fast the reels spin while free-spinning (items per second). |
| Result hold time (ms) | 2500 | How long the landed result stays on screen before it fades. |
| Slot size (%) | 100 | Scales the reel slots and the item icons (50–250%). |
| Horizontal reel (top centre) | off | Single CS:GO-style strip at the top centre instead of reels over the tile. |
| Min item value (gp) | 0 | Drops below this value roll to 'Nothing'. 0 = count everything. |
| Hide rare drop table | on | Leaves the shared rare/gem/mega drop table (uncut gems, half keys, deep rune/dragon drops) out of the reel so a monster's own drops and uniques stand out. Items you actually receive still land. |
| Live wiki fallback | off | Fetch tables live from the wiki for monsters missing from the bundled snapshot. Off by default because it sends your IP to a third-party server. |

### Rarity colours

Each cell is coloured by the item's drop chance. All colours are configurable; defaults:

| Grade | Drop chance | Default |
|---|---|---|
| Always | 100% | pale cyan |
| Common | 1/25 or better | green |
| Uncommon | 1/25 – 1/100 | yellow |
| Rare | 1/100 – 1/1000 | orange |
| Very rare | rarer than 1/1000 | red |
| Varies / random | varies | pink |

## License

BSD-2-Clause. Drop-table data © the OSRS Wiki contributors (CC BY-NC-SA).
