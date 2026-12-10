package com.github.diogogdias.loulette;

import com.google.inject.Provides;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.awt.Color;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameObject;
import net.runelite.api.GameState;
import net.runelite.api.GraphicsObject;
import net.runelite.api.GroundObject;
import net.runelite.api.MenuAction;
import net.runelite.api.MenuEntry;
import net.runelite.api.NPC;
import net.runelite.api.NPCComposition;
import net.runelite.api.ObjectComposition;
import net.runelite.api.Player;
import net.runelite.api.Varbits;
import net.runelite.api.WallObject;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameObjectSpawned;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.GraphicsObjectCreated;
import net.runelite.api.events.GroundObjectSpawned;
import net.runelite.api.events.MenuOpened;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.NpcDespawned;
import net.runelite.api.events.WallObjectSpawned;
import net.runelite.client.audio.AudioPlayer;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.events.NpcLootReceived;
import net.runelite.client.events.ServerNpcLoot;
import net.runelite.client.plugins.loottracker.LootReceived;
import net.runelite.client.util.Text;
import net.runelite.http.api.loottracker.LootRecordType;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStack;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.http.api.item.ItemPrice;

@Slf4j
@PluginDescriptor(
	name = "Lootlette",
	description = "Spins a slot-machine reel of a monster's drop table the moment its HP hits zero and lands on what you actually got",
	tags = {"loot", "drop", "slot", "roll", "reel", "roulette", "fun", "wiki"}
)
public class LoulettePlugin extends Plugin
{
	static final String CONFIG_GROUP = "loulette";
	static final int NOTHING_ID = -999;

	@Inject
	private NpcSpinFilter npcSpinFilter;

	@Inject
	private CollectionLogCatalog collectionLogCatalog;

	// Bosses whose HP bar empties at every phase transition, not just on death. The HP-zero pre-spin would
	// otherwise free-spin a reel mid-fight; these still roll on the actual kill via the loot event.
	private static final Set<String> MULTI_PHASE_BOSSES = new HashSet<>(Arrays.asList(
		"the nightmare", "phosani's nightmare", "verzik vitur", "kalphite queen"
	));

	// Raid room bosses whose rewards come from the raid chest, not the boss. Rolling per-boss just spins their
	// lore-book/journal "Always" unlocks (or nothing); the chest handles the real loot. Suppressed on both the
	// death and loot paths.
	private static final Set<String> RAID_CHEST_BOSSES = new HashSet<>(Arrays.asList(
		// Theatre of Blood
		"the maiden of sugadinti", "maiden of sugadinti", "pestilent bloat", "nylocas vasilias",
		"sotetseg", "xarpus", "verzik vitur",
		// Doom of Mokhaiotl — loot is collected from the post-kill burrow hole, not the boss corpse.
		"doom of mokhaiotl"
	));

	// Bosses looted from their corpse after death (an "Open-stomach"/"Take-eggs" style harvest) rather than on the
	// kill. The death pre-spin would land on "Nothing" when the boss despawns and the harvest would then roll a
	// second reel, so these skip the death pre-spin and roll once, on the harvest loot.
	private static final Set<String> CORPSE_LOOT_BOSSES = new HashSet<>(Arrays.asList(
		"maggot king"
	));

	// Boss reward chests whose loot event name is also the chest's wiki drop-table page. The loot lands in a
	// reward interface (LootReceived EVENT), not off a dying NPC, so roll it as a chest reel over the player.
	private static final Set<String> LOOT_CHESTS = new HashSet<>(Arrays.asList(
		"Lunar Chest"
	));

	/**
	 * A raids reward chest: the reward-room chest object ids (to start the anticipation reel on entry and
	 * anchor it), the loot-event name prefix, the wiki drop-table page, and the unique ("purple") item set.
	 * A purple chest rolls only the uniques; a white chest rolls only the supplies.
	 */
	private static final class RaidChest
	{
		final Set<Integer> objectIds;
		final Set<String> objectNames; // lower-cased reward-room chest object names (multiloc-id safe)
		final String eventPrefix;
		final String page;
		final Set<String> uniqueNames; // lower-cased

		RaidChest(Set<Integer> objectIds, Set<String> objectNames, String eventPrefix, String page, String... uniques)
		{
			this.objectIds = objectIds;
			this.objectNames = objectNames;
			this.eventPrefix = eventPrefix;
			this.page = page;
			this.uniqueNames = new HashSet<>(Arrays.asList(uniques));
		}
	}

	private static final List<RaidChest> RAID_CHESTS = Arrays.asList(
		// Chambers of Xeric — no chest-spawn anticipation. Instead the reel starts on the Olm kill (raid-complete
		// message) and spins until the loot lands (see onChatMessage). Kept here for the unique set + loot event.
		new RaidChest(Collections.emptySet(), Collections.emptySet(),
			"Chambers of Xeric", "Ancient chest",
			"dexterous prayer scroll", "arcane prayer scroll", "twisted buckler", "dragon hunter crossbow",
			"dinh's bulwark", "ancestral hat", "ancestral robe top", "ancestral robe bottom", "dragon claws",
			"elder maul", "kodai insignia", "twisted bow", "olmlet", "twisted ancestral colour kit",
			"metamorphic dust"),
		// Theatre of Blood — reward room chests are per-seat multilocs resolved via getImpostor, so the spawn is
		// special-cased in onGameObjectSpawned (see TOB_CHEST_SPAWN_IDS) rather than matched here. This entry just
		// carries the loot-event name + unique set for landing.
		new RaidChest(Collections.emptySet(), Collections.emptySet(),
			"Theatre of Blood", "Monumental chest",
			"avernic defender hilt", "ghrazi rapier", "sanguinesti staff (uncharged)", "justiciar faceguard",
			"justiciar chestguard", "justiciar legguards", "scythe of vitur (uncharged)", "holy ornament kit",
			"sanguine ornament kit", "sanguine dust", "lil' zik"),
		// Tombs of Amascut — reward room has no reliable per-player chest object (the vault chests don't map to a
		// seat), so the reel is anchored on the shared sarcophagus WallObject in onWallObjectSpawned (see
		// TOA_SARCOPHAGUS_WALL_ID) and narrowed from the tomb varbits. This entry carries the loot-event name +
		// unique set for landing.
		new RaidChest(Collections.emptySet(), Collections.emptySet(),
			"Tombs of Amascut", "Chest (Tombs of Amascut)",
			"osmumten's fang", "tumeken's shadow (uncharged)", "elidinis' ward", "lightbearer", "masori mask",
			"masori body", "masori chaps", "eye of the corruptor", "jewel of the sun", "breach of the scarab",
			"jewel of amascut", "tumeken's guardian"),
		// Doom of Mokhaiotl — the post-kill burrow hole glows gold (object 50940) only when a unique is rolled;
		// match that id alone so the anticipation reel of uniques appears just for golden holes (normal hole is 57285).
		new RaidChest(new HashSet<>(Arrays.asList(50940)), Collections.emptySet(),
			"Doom of Mokhaiotl", "Doom of Mokhaiotl",
			"avernic treads", "eye of ayak (uncharged)", "mokhaiotl cloth", "dom")
	);

	// Theatre of Blood reward room: the five per-seat chests spawn as multilocs (33086-33090) that the client
	// resolves (getImpostor) into owner+rarity variants — 32993 = mine+purple, 32992 = mine+normal, 32991/32990 =
	// a teammate's. Only the local player's own chest should anchor a reel. (Mechanism from the tob-light-colors
	// plugin; the impostor read happens at spawn, before the chest is opened.)
	private static final Set<Integer> TOB_CHEST_SPAWN_IDS = new HashSet<>(
		Arrays.asList(33086, 33087, 33088, 33089, 33090));
	private static final int TOB_CHEST_MINE_NORMAL = 32992;
	private static final int TOB_CHEST_MINE_PURPLE = 32993;

	// Tombs of Amascut reward room: anchor on the shared back-wall sarcophagus (a WallObject, present in all party
	// sizes) and read the tomb varbits to learn purple-vs-white up front, before the chest is opened. Mechanism
	// from LlemonDuck's tombs-of-amascut plugin: varbit 14373 odd => a purple dropped this raid; if any seat varbit
	// reads 2 ("chest key"), that purple belongs to a teammate — otherwise it's the local player's.
	private static final int TOA_SARCOPHAGUS_WALL_ID = 46221;
	private static final int TOA_VARBIT_SARCOPHAGUS_PURPLE = 14373;
	private static final int[] TOA_VARBIT_CHEST_SEATS = {14356, 14357, 14358, 14359, 14360, 14370, 14371, 14372};
	private static final int TOA_VARBIT_CHEST_KEY = 2;

	// A "Nothing" kill fires no loot event at all — RuneLite only posts NpcLootReceived/ServerNpcLoot when the item
	// list is non-empty — so an empty drop can only be inferred from the absence of one. Loot spawns on the tick the
	// corpse despawns, so one spare tick after that is conclusive: no loot event by then means the kill dropped
	// nothing, and the reel lands on "Nothing" instead of free-spinning to the timeout. (Nothing is a normal, common
	// outcome: a TzHaar-Ket is 1,280/2,048 nothing, and still 931/1,536 with a ring of wealth equipped.)
	private static final int NO_LOOT_GRACE_TICKS = 2;
	// The three creatures whose loot RuneLite's LootManager deliberately holds back — the Nightmare by 10 ticks,
	// Duke Sucellus by 5, the Swamp wallbeast by 1 — need to outlast their own delay before that inference is valid.
	private static final int DELAYED_LOOT_GRACE_TICKS = 12;
	private static final Set<String> DELAYED_LOOT_NPCS = new HashSet<>(Arrays.asList(
		"the nightmare", "phosani's nightmare", "duke sucellus", "swamp wallbeast"
	));

	private static final int COINS_ITEM_ID = 995;
	private static final long ENGAGE_MS = 6000;
	// How long a reel free-spins waiting for its loot before giving up. Harvests can take 10s+ to yield, so the
	// spinner is also kept alive as long as the player keeps interacting with the creature (see onGameTick).
	private static final long PRESPIN_TIMEOUT_MS = 15000;
	private static final int MIN_POOL = 6;
	private static final int MIN_LAND_LOOPS = 1;

	@Inject
	private Client client;

	@Inject
	private ClientThread clientThread;

	@Inject
	private ItemManager itemManager;

	@Inject
	private OverlayManager overlayManager;

	@Inject
	private LouletteOverlay overlay;

	// Second instance of the vertical overlay, registered above widgets, so object-anchored chest reels draw over
	// reward-chest interfaces (e.g. the TOB chest) instead of behind them.
	private LouletteOverlay chestOverlay;

	@Inject
	private LouletteReelOverlay reelOverlay;

	@Inject
	private DropTableService dropTableService;

	@Inject
	private LouletteConfig config;

	@Inject
	private ConfigManager configManager;

	@Inject
	private AudioPlayer audioPlayer;

	// NPC names (lower-cased) the player has chosen to never roll a reel for. Persisted in the ignoredNpcs config.
	private final Set<String> ignoredNpcs = ConcurrentHashMap.newKeySet();

	private final List<ActiveRoll> activeRolls = new CopyOnWriteArrayList<>();
	private final Map<String, Set<Integer>> seenDrops = new ConcurrentHashMap<>();
	private final Set<Integer> globalSeen = ConcurrentHashMap.newKeySet();
	private final Map<String, ResolvedTable> tableCache = new ConcurrentHashMap<>();
	// Raids chest page -> resolved unique ("purple") item ids.
	private final Map<String, Set<Integer>> raidUniqueIds = new ConcurrentHashMap<>();
	private final Map<Integer, Long> engagedUntil = new ConcurrentHashMap<>();
	private final Set<Integer> handledDeaths = ConcurrentHashMap.newKeySet();
	// NPC index -> game tick by which its loot must have arrived, or the kill dropped nothing (see onNpcDespawned).
	private final Map<Integer, Integer> lootDeadlineTick = new ConcurrentHashMap<>();
	// Dedupe: monster name (lower) -> game tick its loot was last claimed, per event source. A kill's loot
	// arrives via both NpcLootReceived (ground pile) and ServerNpcLoot (server event); usually on the same tick,
	// but the Nightmare's ground pile spawns ~10 ticks after death (LootManager's delayedLootTick), so a claim
	// from the OTHER source within a short window is the same kill and must not roll a second reel. Same-source
	// claims only dedupe within one tick, so rapid repeat harvests (ServerNpcLoot-only) keep rolling.
	private static final int CROSS_SOURCE_DEDUPE_TICKS = 15;
	private final Map<String, Integer> handledGroundLootTick = new ConcurrentHashMap<>();
	private final Map<String, Integer> handledServerLootTick = new ConcurrentHashMap<>();
	private final Random random = new Random();

	// CoX early switch: between Olm's head death and the chest loot, the "Valuable drop:" chat lines reveal the
	// loot ~3s early. Narrow the spinning reel the instant the first such line lands. 0 = still full pool,
	// 1 = narrowed to supplies (white), 2 = narrowed to uniques (purple); only ever progresses upward.
	private int coxNarrow;

	@Override
	protected void startUp()
	{
		chestOverlay = new LouletteOverlay(client, this, config, itemManager, true);
		overlayManager.add(overlay);
		overlayManager.add(chestOverlay);
		overlayManager.add(reelOverlay);
		loadIgnoredNpcs();
		npcSpinFilter.clear();
		log.debug("Lootlette started");
	}

	@Override
	protected void shutDown()
	{
		overlayManager.remove(overlay);
		overlayManager.remove(chestOverlay);
		overlayManager.remove(reelOverlay);
		activeRolls.clear();
		seenDrops.clear();
		globalSeen.clear();
		tableCache.clear();
		engagedUntil.clear();
		handledDeaths.clear();
		handledGroundLootTick.clear();
		handledServerLootTick.clear();
		lootDeadlineTick.clear();
		log.debug("Loulette stopped");
	}

	List<ActiveRoll> getActiveRolls()
	{
		return activeRolls;
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event)
	{
		// Rarity colours are baked into each cached table's palette, and the rare-drop-table filter is baked
		// into its pool; rebuild cached tables on the next kill when either changes.
		if (CONFIG_GROUP.equals(event.getGroup()) && event.getKey() != null
			&& (event.getKey().startsWith("colour") || event.getKey().equals("hideRareDropTable")))
		{
			tableCache.clear();
		}
		if (CONFIG_GROUP.equals(event.getGroup()) && Arrays.asList("spinSources", "includeSharedDrops", "alwaysIncludeNpcs", "raidRewardSpins", "ignoredNpcs", "wikiDropTables").contains(event.getKey()))
		{
			npcSpinFilter.clear();
			if ("ignoredNpcs".equals(event.getKey())) loadIgnoredNpcs();
			activeRolls.removeIf(roll -> !allowedSource(roll.getMonster()));
		}
	}

	private void loadIgnoredNpcs()
	{
		ignoredNpcs.clear();
		for (String s : config.ignoredNpcs().split(","))
		{
			final String name = s.trim().toLowerCase();
			if (!name.isEmpty())
			{
				ignoredNpcs.add(name);
			}
		}
	}

	private boolean isIgnored(String name)
	{
		return name != null && ignoredNpcs.contains(name.toLowerCase());
	}

	/** Toggle an NPC name on the ignore list, persist it, and drop any reel currently rolling for it. */
	private void setIgnored(String name, boolean ignore)
	{
		if (ignore)
		{
			ignoredNpcs.add(name.toLowerCase());
			activeRolls.removeIf(r -> name.equalsIgnoreCase(r.getMonster()));
		}
		else
		{
			ignoredNpcs.remove(name.toLowerCase());
		}
		configManager.setConfiguration(CONFIG_GROUP, "ignoredNpcs", String.join(",", ignoredNpcs));
		log.debug("{} '{}' (ignore list now {})", ignore ? "ignored" : "unignored", name, ignoredNpcs);
	}

	@Subscribe
	public void onGameTick(GameTick tick)
	{
		// Only the bosses-and-uniques filter reads the collection-log definitions.
		if (client.getGameState() == GameState.LOGGED_IN && config.spinSources() == SpinSources.MEANINGFUL_UNIQUES) collectionLogCatalog.load();
		final long now = System.currentTimeMillis();

		// Track who we're fighting so we only roll for our own kills.
		final Player me = client.getLocalPlayer();
		if (me != null && me.getInteracting() instanceof NPC)
		{
			final NPC target = (NPC) me.getInteracting();
			engagedUntil.put(target.getIndex(), now + ENGAGE_MS);
			// Warm the table while fighting so it's ready by the time it dies (instant for the bundled
			// snapshot; triggers the live fetch only when the fallback is enabled and the monster is unbundled).
			if (target.getName() != null)
			{
				dropTableService.table(target.getName());
			}
		}

		// Start the spin the instant one of our targets' HP hits zero.
		for (NPC npc : client.getNpcs())
		{
			if (npc == null || npc.getName() == null)
			{
				continue;
			}
			final int index = npc.getIndex();
			if (!isDying(npc))
			{
				// Re-arm a reused index: an instanced/respawning boss (e.g. Phosani's Nightmare) that's alive again
				// must roll on its next death, even if its corpse never fired a despawn between kills in the instance.
				if (handledDeaths.remove(index))
				{
					log.debug("re-armed death-spin for '{}' idx={} (alive again)", npc.getName(), index);
				}
				continue;
			}
			if (handledDeaths.contains(index) || !isEngaged(index, now))
			{
				continue;
			}
			handledDeaths.add(index);
			startSpin(npc, now);
		}


		// Keep a still-spinning reel alive while the player keeps interacting with its creature (long harvests).
		final int interactingIndex = me != null && me.getInteracting() instanceof NPC
			? ((NPC) me.getInteracting()).getIndex()
			: -1;

		// A dead creature whose loot never showed up dropped nothing: land its reel on "Nothing" rather than let it
		// free-spin to the timeout. Skipped while the player is still interacting with it (a harvest still yielding).
		final int nowTick = client.getTickCount();
		for (Map.Entry<Integer, Integer> deadline : lootDeadlineTick.entrySet())
		{
			if (nowTick < deadline.getValue() || deadline.getKey() == interactingIndex)
			{
				continue;
			}
			final ActiveRoll roll = findRoll(deadline.getKey());
			lootDeadlineTick.remove(deadline.getKey());
			if (roll != null)
			{
				log.debug("no loot event for '{}' -> land Nothing", roll.getMonster());
				finaliseRoll(roll, Collections.emptyList(),
					dropTableService.table(roll.getMonster()).getNow(Collections.emptyList()));
			}
		}

		activeRolls.removeIf(roll ->
		{
			if (roll.done(now, config.resultHoldMs(), config.fadeMs()))
			{
				return true;
			}
			if (roll.isFinalised())
			{
				return false;
			}
			// A chest anticipation reel lingers until the chest is opened or 2x the result-hold time passes; a
			// persistent (Olm-kill) one spins until the loot lands, capped by a long safety timeout.
			if (roll.isAnticipation())
			{
				final long ttl = roll.isPersistent()
					? config.anticipationTimeoutSeconds() * 1000L
					: 2L * config.resultHoldMs();
				return now > roll.getSpinStartMs() + ttl;
			}
			return now > roll.getSpinStartMs() + PRESPIN_TIMEOUT_MS && roll.getNpcIndex() != interactingIndex;
		});
		engagedUntil.values().removeIf(expiry -> expiry < now);
	}

	@Subscribe
	public void onNpcDespawned(NpcDespawned event)
	{
		final int index = event.getNpc().getIndex();
		handledDeaths.remove(index);
		// The corpse is gone, so its loot (if any) spawned on this tick. Give the loot event a tick to reach us; if
		// it hasn't by the deadline, the kill dropped nothing and the still-spinning reel lands on "Nothing".
		final ActiveRoll roll = findRoll(index);
		if (roll != null)
		{
			final int grace = DELAYED_LOOT_NPCS.contains(roll.getMonster().toLowerCase())
				? DELAYED_LOOT_GRACE_TICKS
				: NO_LOOT_GRACE_TICKS;
			lootDeadlineTick.put(index, client.getTickCount() + grace);
		}
	}

	/** When the ignore toggle is on, add a Lootlette-ignore / -unignore option to NPC right-click menus. */
	@Subscribe
	public void onMenuOpened(MenuOpened event)
	{
		if (!config.rightClickIgnore())
		{
			return;
		}
		NPC npc = null;
		String target = null;
		for (MenuEntry entry : event.getMenuEntries())
		{
			if (entry.getNpc() != null && entry.getNpc().getName() != null)
			{
				npc = entry.getNpc();
				target = entry.getTarget();
				break;
			}
		}
		if (npc == null)
		{
			return;
		}
		final String name = npc.getName();
		final boolean ignored = isIgnored(name);
		client.createMenuEntry(1)
			.setOption(ignored ? "Lootlette-unignore" : "Lootlette-ignore")
			.setTarget(target)
			.setType(MenuAction.RUNELITE)
			.onClick(e -> setIgnored(name, !ignored));
	}

	/** Clicking an NPC resolves its drop table ahead of time, so its pool and rarity colours are ready when it dies. */
	@Subscribe
	public void onMenuOptionClicked(MenuOptionClicked event)
	{
		final MenuEntry entry = event.getMenuEntry();
		final NPC npc = entry.getNpc();
		if (npc == null || npc.getName() == null || tableCache.containsKey(npc.getName().toLowerCase()))
		{
			return;
		}
		final String monster = npc.getName();
		dropTableService.table(monster).thenAccept(entries ->
			clientThread.invoke(() -> resolveTable(monster, entries)));
	}

	/** HP hit zero: begin free-spinning a reel over the dying NPC's tile. */
	private void startSpin(NPC npc, long now)
	{
		final String monster = npc.getName();
		if (isIgnored(monster))
		{
			log.debug("skip spin '{}' (ignored)", monster);
			return;
		}
		if (CORPSE_LOOT_BOSSES.contains(monster.toLowerCase()))
		{
			log.debug("skip spin '{}' (looted from its corpse; rolls on the harvest)", monster);
			return;
		}
		// Chambers of Xeric: the Great Olm head dying is the kill. Start a persistent full-table reel here that
		// spins (top-centre) through the walk to the reward room and lands when the Ancient chest loot resolves.
		if ("Great Olm".equals(monster))
		{
			final RaidChest cox = raidByEventName("Chambers of Xeric");
			if (cox != null && !hasRollFor(cox.page))
			{
				log.debug("Great Olm HEAD died -> start CoX full-pool anticipation");
				coxNarrow = 0;
				startChestAnticipation(cox, npc.getWorldLocation(), true, true, true);
			}
			return;
		}
		// Inside Chambers of Xeric every room creature's loot is delivered by the Ancient chest, not the corpse, so
		// rolling per-kill either lands on the wrong (wiki) table or never lands at all (no loot event). Suppress
		// everything in here; only the Olm head (handled above) drives the chest anticipation.
		if (client.getVarbitValue(Varbits.IN_RAID) > 0)
		{
			log.debug("skip spin '{}' (inside CoX; loot comes from the chest)", monster);
			return;
		}
		if (isRaidChestBoss(monster))
		{
			log.debug("skip spin '{}' (raid boss; loot comes from the chest)", monster);
			return;
		}
		if (!npcSpinFilter.allows(monster)) return;
		// Multi-phase bosses only reach here on the real death (isDying gates them to isDead), so no special-case
		// is needed — fall through and pre-spin like any other kill.
		if (!hasDropTable(monster))
		{
			log.debug("skip spin '{}' (no drop table)", monster);
			return;
		}
		ResolvedTable table = tableCache.get(monster.toLowerCase());
		if (table == null)
		{
			// Instant for bundled monsters; triggers the live fetch (if enabled) for unbundled ones.
			final List<DropEntry> entries = dropTableService.table(monster).getNow(null);
			if (entries != null && !entries.isEmpty())
			{
				table = resolveTable(monster, entries);
			}
		}
		// Nothing is rolled for a guaranteed-only drop table (e.g. ToB Maiden), so don't spin a reel for it.
		if (table != null && table.isAlwaysOnly())
		{
			log.debug("skip spin '{}' (only guaranteed drops)", monster);
			return;
		}
		final ActiveRoll roll = new ActiveRoll(npc.getIndex(), npc.getWorldLocation(), now, monster);
		final NPCComposition comp = npc.getComposition();
		if (comp != null)
		{
			roll.setNpcSize(comp.getSize());
		}
		roll.setPalette(table != null ? table.getPalette() : Collections.emptyMap());
		activeRolls.add(roll);

		// Always show a spinner during the death animation, even with no drop data yet.
		final List<Integer> symbols = new ArrayList<>(spinnerPool(monster));
		symbols.add(NOTHING_ID);
		padTo(symbols, MIN_POOL);
		Collections.shuffle(symbols, random);
		roll.getReels().add(new SlotReel(symbols, now, config.spinSpeed()));

		log.debug("startSpin '{}' (hp zero)", monster);
	}

	/**
	 * Strict drop-table check: only spin when we have evidence the NPC actually drops loot — either we've
	 * looted it before this session, or the bundled/live table is non-empty. NPCs with no drop table and
	 * tables not yet fetched are skipped; the loot event will still roll real drops.
	 */
	private boolean hasDropTable(String monster)
	{
		final String key = monster.toLowerCase();
		final Set<Integer> seen = seenDrops.get(key);
		if (seen != null && !seen.isEmpty())
		{
			return true;
		}
		final List<DropEntry> entries = dropTableService.table(monster).getNow(null);
		return entries != null && !entries.isEmpty();
	}

	private List<Integer> spinnerPool(String monster)
	{
		final ResolvedTable table = tableCache.get(monster.toLowerCase());
		if (table != null && !table.getPool().isEmpty())
		{
			return table.getPool();
		}
		final Set<Integer> seen = seenDrops.get(monster.toLowerCase());
		if (seen != null && !seen.isEmpty())
		{
			return new ArrayList<>(seen);
		}
		if (!globalSeen.isEmpty())
		{
			return new ArrayList<>(globalSeen);
		}
		return Collections.emptyList();
	}

	private boolean isDying(NPC npc)
	{
		// Multi-phase bosses (Nightmare, Verzik, KQ…) drop their HP bar to zero mid-fight — e.g. breaking the
		// Nightmare's shield reads as healthRatio==0 without a death. Count only the real death animation for
		// those, so a phase/shield break neither pre-spins a reel nor burns the one-shot death slot.
		final String name = npc.getName();
		if (name != null && MULTI_PHASE_BOSSES.contains(name.toLowerCase()))
		{
			return npc.isDead();
		}
		return npc.isDead() || (npc.getHealthScale() > 0 && npc.getHealthRatio() == 0);
	}

	@Subscribe
	public void onNpcLootReceived(NpcLootReceived event)
	{
		final NPC npc = event.getNpc();
		if (npc == null || npc.getName() == null || isRaidChestBoss(npc.getName()) || isIgnored(npc.getName()) || !npcSpinFilter.allows(npc.getName()))
		{
			return;
		}
		final Collection<ItemStack> items = event.getItems();
		if (items == null || items.isEmpty())
		{
			return;
		}
		if (!claimLoot(npc.getName(), false))
		{
			return;
		}

		rollFor(npc.getIndex(), npc.getWorldLocation(), npc.getName(), new ArrayList<>(items), false);
	}

	/**
	 * Sailing creatures (and other server-tracked sources) are harvested, not killed, so they fire no death
	 * animation and no NpcLootReceived — only ServerNpcLoot. Roll for those here. Combat kills also fire this,
	 * but they're already owned by the death/NpcLootReceived path, so skip any creature with an active roll.
	 */
	@Subscribe
	public void onServerNpcLoot(ServerNpcLoot event)
	{
		final NPCComposition comp = event.getComposition();
		if (comp == null || comp.getName() == null)
		{
			return;
		}
		final String name = Text.removeTags(comp.getName());
		final Collection<ItemStack> items = event.getItems();
		log.debug("onServerNpcLoot '{}' id={} items={}", name, comp.getId(), items == null ? -1 : items.size());
		if (name.isEmpty() || "null".equals(name) || items == null || items.isEmpty()
			|| isRaidChestBoss(name) || isIgnored(name) || !npcSpinFilter.allows(name))
		{
			return;
		}
		// Dedupe against NpcLootReceived, which also fires for combat kills (usually same tick, delayed for
		// the Nightmare-style bosses whose ground pile spawns late).
		if (!claimLoot(name, true))
		{
			return;
		}

		// Anchor over the creature being harvested (the one we're interacting with, else nearest of that id).
		final Player me = client.getLocalPlayer();
		NPC npc = me != null && me.getInteracting() instanceof NPC ? (NPC) me.getInteracting() : null;
		if (npc == null || npc.getId() != comp.getId())
		{
			npc = findSceneNpc(comp.getId());
		}
		final WorldPoint loc = npc != null && npc.getWorldLocation() != null
			? npc.getWorldLocation()
			: (me != null ? me.getWorldLocation() : null);
		log.debug("onServerNpcLoot rolling '{}' loc={} npcIndex={}", name, loc, npc != null ? npc.getIndex() : -1);
		rollFor(npc != null ? npc.getIndex() : -1, loc, name, new ArrayList<>(items), false);
	}

	/**
	 * Claims a loot event for a creature; returns false if it's a duplicate of an already-claimed one — the same
	 * source firing again this tick, or the other source having fired within the cross-source window (the
	 * Nightmare's ground pile lags the server event by ~10 ticks). A rejected claim is not recorded, so a
	 * same-tick pair (ground+server) for kill A doesn't push the window forward and block kill B moments later.
	 */
	private boolean claimLoot(String monster, boolean serverSource)
	{
		final int tick = client.getTickCount();
		final String key = monster.toLowerCase();
		final Map<String, Integer> same = serverSource ? handledServerLootTick : handledGroundLootTick;
		final Map<String, Integer> other = serverSource ? handledGroundLootTick : handledServerLootTick;
		final Integer otherPrev = other.get(key);
		if (otherPrev != null && tick - otherPrev <= CROSS_SOURCE_DEDUPE_TICKS)
		{
			return false;
		}
		final Integer prev = same.put(key, tick);
		return prev == null || prev != tick;
	}

	/**
	 * An unfinalised roll for this creature means a combat kill is mid-flight (death pre-spin awaiting its loot),
	 * so ServerNpcLoot should defer to it. A finalised, still-lingering roll (e.g. the previous harvest yield)
	 * must NOT match, or rapid harvests get wrongly suppressed.
	 */
	private ActiveRoll findUnfinalisedRollByName(String monster)
	{
		for (ActiveRoll roll : activeRolls)
		{
			if (!roll.isFinalised() && monster.equalsIgnoreCase(roll.getMonster()))
			{
				return roll;
			}
		}
		return null;
	}

	/** Finds the nearest scene NPC matching a composition id, to anchor a harvest reel over the creature. */
	private NPC findSceneNpc(int npcId)
	{
		final Player me = client.getLocalPlayer();
		final WorldPoint mine = me != null ? me.getWorldLocation() : null;
		NPC nearest = null;
		int best = Integer.MAX_VALUE;
		for (NPC npc : client.getNpcs())
		{
			if (npc == null || npc.getId() != npcId)
			{
				continue;
			}
			final WorldPoint loc = npc.getWorldLocation();
			if (loc == null)
			{
				continue;
			}
			if (mine == null)
			{
				return npc;
			}
			final int dist = mine.distanceTo(loc);
			if (dist < best)
			{
				best = dist;
				nearest = npc;
			}
		}
		return nearest;
	}

	/**
	 * True while any object-anchored reward-room anticipation reel is live (TOB / ToA / Doom — forceVertical) —
	 * scopes the reward-room diagnostics below so we capture the player-chest marker (TOB arrow, ToA key, ...).
	 */
	private boolean rewardRoomDiagActive()
	{
		for (ActiveRoll roll : activeRolls)
		{
			if (!roll.isFinalised() && roll.isAnticipation() && roll.isForceVertical())
			{
				return true;
			}
		}
		return false;
	}

	/** Resolves an object's impostor (owner/state variant) id, or -1 if it has none or isn't ready (ToA NPEs early). */
	private static int safeImpostorId(ObjectComposition def)
	{
		if (def == null)
		{
			return -1;
		}
		try
		{
			final ObjectComposition imp = def.getImpostor();
			return imp != null ? imp.getId() : -1;
		}
		catch (RuntimeException ex)
		{
			return -1;
		}
	}

	/** Snapshot of the ToA per-seat varbits (and the purple varbit), to correlate a chest with its owner. */
	private String toaSeatVarbitDump()
	{
		final StringBuilder sb = new StringBuilder();
		sb.append("purple=").append(client.getVarbitValue(TOA_VARBIT_SARCOPHAGUS_PURPLE));
		for (int vb : TOA_VARBIT_CHEST_SEATS)
		{
			sb.append(' ').append(vb).append('=').append(client.getVarbitValue(vb));
		}
		return sb.toString();
	}

	/** Entering a raid's reward room: spawn an anticipation reel on the chest, free-spinning its unique table. */
	@Subscribe
	public void onGameObjectSpawned(GameObjectSpawned event)
	{
		final GameObject obj = event.getGameObject();
		final ObjectComposition def = client.getObjectDefinition(obj.getId());
		final String name = def != null ? def.getName() : null;
		// Debug aid: surface reward chest / loot-hole object ids/names/locations so the matching set can be verified.
		if (name != null && !"null".equals(name) && matchesAny(name.toLowerCase(),
			"chest", "sarcophagus", "hole", "burrow", "mokhaiotl", "doom", "remains"))
		{
			log.debug("object spawned id={} name='{}' loc={}", obj.getId(), name, obj.getWorldLocation());
		}
		// Reward-room diagnostics: while a chest anticipation reel is live, log EVERY game object near the player
		// (not just chests), with a SAFE impostor probe — TOB marks the player's chest via getImpostor() (32992/3),
		// and ToA likely does too; the probe is wrapped because ToA's impostor varbit NPEs if read too early.
		if (rewardRoomDiagActive())
		{
			log.debug("reward gameobj id={} impostor={} name='{}' loc={} actions={}", obj.getId(),
				safeImpostorId(def), name, obj.getWorldLocation(),
				def != null ? Arrays.toString(def.getActions()) : "null");
		}
		// Theatre of Blood: resolve the per-seat multiloc to its owner+rarity impostor; only the local player's
		// own chest (32992/32993) anchors a reel — teammates' chests (32990/32991) are skipped.
		if (TOB_CHEST_SPAWN_IDS.contains(obj.getId()))
		{
			final ObjectComposition imp = def != null ? def.getImpostor() : null;
			final int impId = imp != null ? imp.getId() : -1;
			log.debug("ToB chest spawn id={} impostor={}", obj.getId(), impId);
			if (impId == TOB_CHEST_MINE_NORMAL || impId == TOB_CHEST_MINE_PURPLE)
			{
				final RaidChest tob = raidByEventName("Theatre of Blood");
				if (tob != null && !hasRollFor(tob.page))
				{
					// Vertical, persistent reel over my chest; lands when the loot event fires on open. The impostor
					// already tells us the rarity, so narrow immediately: purple (32993) cycles uniques, normal
					// (32992) cycles the regular supply pool — a white chest never spins purples.
					startChestAnticipation(tob, obj.getWorldLocation(), false, true, true);
					final ActiveRoll roll = findUnfinalisedRollByName(tob.page);
					if (roll != null)
					{
						switchAnticipationPool(roll, impId == TOB_CHEST_MINE_PURPLE, tob);
					}
				}
			}
			return;
		}
		// ToB and ToA are special-cased above (impostor / sarcophagus); the only GameObject-matched raid left here
		// is Doom's golden hole, which spawns only when a unique rolled — spin the uniques pool on a short timeout.
		final RaidChest raid = raidByObject(obj.getId(), name);
		if (raid == null || hasRollFor(raid.page))
		{
			return;
		}
		startChestAnticipation(raid, obj.getWorldLocation(), false, false, false);
	}

	/** Reward-room diagnostics: ground objects (the player-chest marker may be a ground decoration). */
	@Subscribe
	public void onGroundObjectSpawned(GroundObjectSpawned event)
	{
		if (!rewardRoomDiagActive())
		{
			return;
		}
		final GroundObject obj = event.getGroundObject();
		final ObjectComposition def = client.getObjectDefinition(obj.getId());
		log.debug("reward groundobj id={} name='{}' loc={}", obj.getId(),
			def != null ? def.getName() : null, obj.getWorldLocation());
	}

	/** Reward-room diagnostics: graphics objects (the TOB arrow / ToA key marker is most likely a SpotAnim here). */
	@Subscribe
	public void onGraphicsObjectCreated(GraphicsObjectCreated event)
	{
		if (!rewardRoomDiagActive())
		{
			return;
		}
		final GraphicsObject go = event.getGraphicsObject();
		log.debug("reward gfxobj id={} loc={} player={} seatVarbits={}", go.getId(),
			WorldPoint.fromLocalInstance(client, go.getLocation()),
			client.getLocalPlayer() != null ? client.getLocalPlayer().getWorldLocation() : null,
			toaSeatVarbitDump());
	}

	/**
	 * Tombs of Amascut: the tomb reward room's shared back-wall sarcophagus spawns on entry. Anchor a vertical,
	 * persistent, full-pool reel on it and narrow to purple/white immediately from the tomb varbits (it lands on
	 * the real loot when the chest is opened). There's no per-seat chest object that maps to the local player, so
	 * this shared anchor is the reliable choice in every party size.
	 */
	@Subscribe
	public void onWallObjectSpawned(WallObjectSpawned event)
	{
		final WallObject obj = event.getWallObject();
		if (obj.getId() != TOA_SARCOPHAGUS_WALL_ID)
		{
			return;
		}
		final RaidChest toa = raidByEventName("Tombs of Amascut");
		if (toa == null || hasRollFor(toa.page))
		{
			return;
		}
		startChestAnticipation(toa, obj.getWorldLocation(), false, true, true);

		// Early narrow: a purple this raid (varbit 14373 odd) that no other seat owns (no seat varbit == 2) is mine.
		final boolean purpleThisRaid = client.getVarbitValue(TOA_VARBIT_SARCOPHAGUS_PURPLE) % 2 != 0;
		boolean purpleMine = true;
		for (int vb : TOA_VARBIT_CHEST_SEATS)
		{
			if (client.getVarbitValue(vb) == TOA_VARBIT_CHEST_KEY)
			{
				purpleMine = false;
				break;
			}
		}
		final boolean myChestPurple = purpleThisRaid && purpleMine;
		log.debug("ToA sarcophagus spawned -> anticipation (purpleThisRaid={} mine={} -> {})",
			purpleThisRaid, purpleMine, myChestPurple ? "uniques" : "supplies");
		final ActiveRoll roll = findUnfinalisedRollByName(toa.page);
		if (roll != null)
		{
			switchAnticipationPool(roll, myChestPurple, toa);
		}
	}

	/**
	 * Raids reward chests don't fire NpcLootReceived and have no dying NPC, so roll straight off the chest loot.
	 * A purple chest (loot contains a unique) rolls only the uniques; a white chest rolls only the supplies.
	 */
	@Subscribe
	public void onLootReceived(LootReceived event)
	{
		if (event.getType() != LootRecordType.EVENT)
		{
			return;
		}
		if (LOOT_CHESTS.contains(event.getName()))
		{
			rollLootChest(event.getName(), event.getItems());
			return;
		}
		final RaidChest raid = raidByEventName(event.getName());
		if (raid == null || !shouldSpinChest(raid))
		{
			return;
		}
		final Collection<ItemStack> items = event.getItems();
		if (items == null || items.isEmpty())
		{
			return;
		}
		final List<ItemStack> loot = new ArrayList<>(items);
		final Set<Integer> uniqueIds = resolveUniqueIds(raid);
		boolean purple = false;
		for (ItemStack s : loot)
		{
			if (uniqueIds.contains(s.getId()))
			{
				purple = true;
				break;
			}
		}

		if (log.isDebugEnabled())
		{
			final StringBuilder sb = new StringBuilder();
			for (ItemStack s : loot)
			{
				sb.append(itemManager.getItemComposition(s.getId()).getName())
					.append(" x").append(s.getQuantity()).append("; ");
			}
			log.debug("LootReceived '{}' purple={} items=[{}]", raid.page, purple, sb);
		}

		// Reuse the still-spinning anticipation reel so it lands in place; else anchor a fresh one. Either way,
		// re-anchor onto the player's own tile: opening your chest means you're standing at it, so the landed
		// vertical slot settles on YOUR chest rather than the first party chest that happened to spawn the reel.
		final Player me = client.getLocalPlayer();
		final WorldPoint mine = me != null ? me.getWorldLocation() : null;
		ActiveRoll roll = findUnfinalisedRollByName(raid.page);
		if (roll == null)
		{
			// No surviving anticipation reel: anchor a fresh one. CoX renders on the top strip; every other chest
			// is pinned vertical over the player's own chest tile.
			final boolean cox = "Chambers of Xeric".equals(raid.page);
			roll = new ActiveRoll(-1, mine, System.currentTimeMillis(), raid.page);
			roll.setForceHorizontal(cox);
			roll.setForceVertical(!cox);
			activeRolls.add(roll);
		}
		else if (mine != null)
		{
			roll.setLocation(mine);
		}
		finaliseChestRoll(raid, roll, loot, purple);
	}

	/**
	 * A boss reward chest (Moons of Peril's Lunar Chest): roll its wiki table as a chest reel pinned vertical over
	 * the player, drawn above widgets so it sits over the reward interface rather than behind it.
	 */
	private void rollLootChest(String page, Collection<ItemStack> items)
	{
		final Player me = client.getLocalPlayer();
		if (items == null || items.isEmpty() || me == null || !allowedSource(page))
		{
			return;
		}
		final ActiveRoll roll = new ActiveRoll(-1, me.getWorldLocation(), System.currentTimeMillis(), page);
		roll.setForceVertical(true);
		activeRolls.add(roll);
		finaliseRoll(roll, new ArrayList<>(items), dropTableService.table(page).getNow(Collections.emptyList()));
	}

	/**
	 * CoX early switch: after Olm's head dies the chest loot is announced as "Valuable drop:" game messages ~3s
	 * before the chest loot event. Flag whether any names a unique (purple) and remember the tick, so the spinning
	 * reel can be narrowed one tick later (after the whole burst is in) — see onGameTick.
	 */
	@Subscribe
	public void onChatMessage(ChatMessage event)
	{
		final String msg = Text.removeTags(event.getMessage());
		if (msg == null || msg.isEmpty())
		{
			return;
		}
		if (log.isDebugEnabled())
		{
			log.debug("chat[{}]: '{}'", event.getType(), msg);
		}

		if (coxNarrow == 2 || !msg.startsWith("Valuable drop:"))
		{
			return;
		}
		final RaidChest raid = raidByEventName("Chambers of Xeric");
		if (raid == null)
		{
			return;
		}
		final ActiveRoll cox = findUnfinalisedRollByName(raid.page);
		if (cox == null)
		{
			return;
		}
		final String lower = msg.toLowerCase();
		boolean unique = false;
		for (String uname : raid.uniqueNames)
		{
			if (lower.contains(uname))
			{
				unique = true;
				break;
			}
		}
		// Narrow immediately. A unique line upgrades a prior supply-narrow to uniques (purple); supplies only
		// narrow if we're still on the full pool, so a purple is never downgraded to white by a later supply line.
		if (unique)
		{
			switchAnticipationPool(cox, true, raid);
			coxNarrow = 2;
		}
		else if (coxNarrow == 0)
		{
			switchAnticipationPool(cox, false, raid);
			coxNarrow = 1;
		}
	}

	/** Builds a free-spinning reel cycling the raid's unique ("purple") table, anchored over the reward chest. */
	private void startChestAnticipation(RaidChest raid, WorldPoint loc)
	{
		startChestAnticipation(raid, loc, false, false, false);
	}

	/**
	 * Once the chest's rarity is revealed early (CoX "Valuable drop:" lines, ToA tomb varbits), swap the
	 * still-spinning full-pool reel to uniques-only (purple) or supplies-only (white) in place, keeping it
	 * spinning. It lands later on the real loot.
	 */
	private void switchAnticipationPool(ActiveRoll roll, boolean purple, RaidChest raid)
	{
		if (raid == null || roll.getReels().isEmpty())
		{
			return;
		}
		if (!shouldSpinChest(raid)) return;
		final List<DropEntry> entries = dropTableService.table(raid.page).getNow(Collections.emptyList());
		final ResolvedTable table = entries.isEmpty() ? tableCache.get(raid.page.toLowerCase()) : resolveTable(raid.page, entries);
		final Set<Integer> uniqueIds = resolveUniqueIds(raid);

		final List<Integer> symbols = new ArrayList<>();
		if (purple)
		{
			symbols.addAll(uniqueIds);
		}
		else if (table != null)
		{
			for (int id : table.getPool())
			{
				if (!uniqueIds.contains(id))
				{
					symbols.add(id);
				}
			}
		}
		symbols.add(NOTHING_ID);
		padTo(symbols, MIN_POOL);
		Collections.shuffle(symbols, random);

		final SlotReel old = roll.getReels().get(0);
		roll.getReels().set(0, new SlotReel(symbols, old.getSpinStartMs(), config.spinSpeed()));
		log.debug("CoX early switch -> {} pool ({} symbols)", purple ? "uniques-only" : "regular-only", symbols.size());
	}

	/**
	 * @param forceHorizontal render the reel on the top-centre strip rather than over a world tile (CoX, where the
	 *                        kill happens far from the chest).
	 * @param persistent      keep spinning until the loot lands instead of timing out after 2x the hold (CoX).
	 * @param fullPool        spin the whole drop table rather than just the uniques (CoX, so a white chest isn't
	 *                        misleadingly cycling purples for the long Olm-kill-to-chest wait).
	 */
	private void startChestAnticipation(RaidChest raid, WorldPoint loc, boolean forceHorizontal, boolean persistent,
		boolean fullPool)
	{
		if (!shouldSpinChest(raid)) return;
		final List<DropEntry> entries = dropTableService.table(raid.page).getNow(Collections.emptyList());
		final ResolvedTable table = entries.isEmpty() ? tableCache.get(raid.page.toLowerCase()) : resolveTable(raid.page, entries);

		final ActiveRoll roll = new ActiveRoll(-1, loc, System.currentTimeMillis(), raid.page);
		roll.setAnticipation(true);
		roll.setForceHorizontal(forceHorizontal);
		// A reel anchored to the chest/hole tile (everything except CoX's top-strip reel) is pinned vertical so it
		// stays over the object regardless of the global horizontal display toggle.
		roll.setForceVertical(!forceHorizontal);
		roll.setPersistent(persistent);
		if (table != null)
		{
			roll.setPalette(table.getPalette());
		}
		activeRolls.add(roll);

		final List<Integer> symbols = new ArrayList<>(
			fullPool && table != null ? table.getPool() : resolveUniqueIds(raid));
		symbols.add(NOTHING_ID);
		padTo(symbols, MIN_POOL);
		Collections.shuffle(symbols, random);
		roll.getReels().add(new SlotReel(symbols, roll.getSpinStartMs(), config.spinSpeed()));
		log.debug("chest anticipation '{}' (fullPool={})", raid.page, fullPool);
	}

	/** Lands a chest reel: purples roll only the unique pool, whites roll only the supply pool. */
	private void finaliseChestRoll(RaidChest raid, ActiveRoll roll, List<ItemStack> items, boolean purple)
	{
		if (!shouldSpinChest(raid)) return;
		final List<DropEntry> entries = dropTableService.table(raid.page).getNow(Collections.emptyList());
		final ResolvedTable table = entries.isEmpty() ? tableCache.get(raid.page.toLowerCase()) : resolveTable(raid.page, entries);
		if (table != null)
		{
			roll.setPalette(table.getPalette());
		}
		final Set<Integer> uniqueIds = resolveUniqueIds(raid);

		final Set<Integer> pool = new LinkedHashSet<>();
		final List<ItemStack> hits = new ArrayList<>();
		if (purple)
		{
			pool.addAll(uniqueIds);
			for (ItemStack s : items)
			{
				if (uniqueIds.contains(s.getId()))
				{
					hits.add(s);
				}
			}
		}
		else
		{
			final Set<Integer> alwaysIds = table != null ? table.getAlwaysIds() : Collections.emptySet();
			if (table != null)
			{
				for (int id : table.getPool())
				{
					if (!uniqueIds.contains(id))
					{
						pool.add(id);
					}
				}
			}
			for (ItemStack s : items)
			{
				if (uniqueIds.contains(s.getId()) || alwaysIds.contains(s.getId()))
				{
					continue;
				}
				// Min-value filter applies only to known (tradeable) prices; keep untradeables (price 0).
				final long price = itemManager.getItemPrice(s.getId());
				if (price > 0 && price < config.minItemValue())
				{
					continue;
				}
				hits.add(s);
				pool.add(s.getId());
			}
		}
		hits.sort((a, b) -> Long.compare(value(b), value(a)));

		int rolls = Math.min(Math.max(hits.size(), 1), config.maxReels());
		pool.add(NOTHING_ID);
		final List<Integer> basePool = new ArrayList<>(pool);
		final long now = System.currentTimeMillis();
		final int settle = config.settleMs();
		final List<SlotReel> reels = new ArrayList<>();

		final int hitCount = Math.min(hits.size(), rolls);
		for (int i = 0; i < hitCount; i++)
		{
			final ItemStack s = hits.get(i);
			reels.add(buildReel(basePool, roll.getSpinStartMs(), now, s.getId(), s.getQuantity(), settle));
		}
		for (int i = hitCount; i < rolls; i++)
		{
			reels.add(buildReel(basePool, roll.getSpinStartMs(), now, NOTHING_ID, 1, settle));
		}
		roll.setReels(reels);
		// A purple chest with a real unique hit is the headline "you got a unique" moment — cha-ching.
		if (purple && !hits.isEmpty())
		{
			playUniqueSound();
		}
		log.debug("finalise chest '{}' purple={} rolls={} hits={}", raid.page, purple, rolls, hits.size());
	}

	private static final String CHA_CHING_WAV = "cha-ching.wav";

	/** Plays the 'cha-ching' sound for a unique drop (raid purple or a very rare hit), if enabled. */
	private void playUniqueSound()
	{
		if (!config.uniqueDropSound())
		{
			return;
		}
		try
		{
			audioPlayer.play(getClass(), CHA_CHING_WAV, 0f);
		}
		catch (Exception e)
		{
			log.debug("could not play unique-drop sound", e);
		}
	}

	private static boolean matchesAny(String haystack, String... needles)
	{
		for (String n : needles)
		{
			if (haystack.contains(n))
			{
				return true;
			}
		}
		return false;
	}

	private boolean shouldSpinChest(RaidChest raid)
	{
		if ("Doom of Mokhaiotl".equals(raid.eventPrefix))
			return !isIgnored(raid.page) && npcSpinFilter.allows(raid.page);
		return config.raidRewardSpins();
	}

	private boolean allowedSource(String source)
	{
		for (RaidChest raid : RAID_CHESTS)
			if (raid.page.equalsIgnoreCase(source)) return shouldSpinChest(raid);
		return !isIgnored(source) && npcSpinFilter.allows(source);
	}

	/** True for raid room bosses whose loot is delivered by the raid chest, so they must not roll themselves. */
	private static boolean isRaidChestBoss(String name)
	{
		return name != null && RAID_CHEST_BOSSES.contains(name.toLowerCase());
	}

	private static RaidChest raidByObject(int id, String name)
	{
		final String lower = name == null ? null : name.toLowerCase();
		for (RaidChest raid : RAID_CHESTS)
		{
			if (raid.objectIds.contains(id) || (lower != null && raid.objectNames.contains(lower)))
			{
				return raid;
			}
		}
		return null;
	}

	private static RaidChest raidByEventName(String name)
	{
		if (name == null)
		{
			return null;
		}
		for (RaidChest raid : RAID_CHESTS)
		{
			if (name.startsWith(raid.eventPrefix))
			{
				return raid;
			}
		}
		return null;
	}

	private Set<Integer> resolveUniqueIds(RaidChest raid)
	{
		return raidUniqueIds.computeIfAbsent(raid.page, k ->
		{
			final Set<Integer> ids = new HashSet<>();
			for (String name : raid.uniqueNames)
			{
				final int id = resolveItemId(name);
				if (id > 0)
				{
					ids.add(id);
				}
			}
			return ids;
		});
	}

	/** True if any roll (spinning or landed) is already showing for this chest page. */
	private boolean hasRollFor(String page)
	{
		for (ActiveRoll roll : activeRolls)
		{
			if (page.equalsIgnoreCase(roll.getMonster()))
			{
				return true;
			}
		}
		return false;
	}

	/** Records the drop and spins a roll for a loot source (NPC kill or raids chest), reusing any in-flight roll. */
	private void rollFor(int index, WorldPoint location, String source, List<ItemStack> items, boolean forceHorizontal)
	{
		if (isIgnored(source) || !npcSpinFilter.allows(source)) return;
		final Set<Integer> seen = seenDrops.computeIfAbsent(source.toLowerCase(), k -> ConcurrentHashMap.newKeySet());
		for (ItemStack s : items)
		{
			seen.add(s.getId());
			globalSeen.add(s.getId());
		}

		ActiveRoll roll = index >= 0 ? findRoll(index) : null;
		if (roll == null)
		{
			// Land the creature's spinning death/harvest pre-spin if one exists (it may be anchored under a
			// different index, e.g. a harvest creature detected as "dying"), so it settles on the real loot.
			roll = findUnfinalisedRollByName(source);
		}
		if (roll == null)
		{
			roll = new ActiveRoll(index, location, System.currentTimeMillis(), source);
			roll.setForceHorizontal(forceHorizontal);
			activeRolls.add(roll);
		}
		final ActiveRoll target = roll;

		final CompletableFuture<List<DropEntry>> future = dropTableService.table(source);
		final List<DropEntry> cached = future.getNow(null);
		if (cached != null)
		{
			finaliseRoll(target, items, cached);
		}
		else
		{
			future.thenAccept(entries ->
				clientThread.invoke(() -> finaliseRoll(target, items, entries)));
		}
	}

	private void finaliseRoll(ActiveRoll roll, List<ItemStack> items, List<DropEntry> entries)
	{
		// Filtered out (ignored, or the filter changed while the loot was in flight): drop the spinning reel too,
		// or it would free-spin until the timeout.
		if (isIgnored(roll.getMonster()) || !npcSpinFilter.allows(roll.getMonster()))
		{
			activeRolls.remove(roll);
			return;
		}
		final ResolvedTable table = !entries.isEmpty()
			? resolveTable(roll.getMonster(), entries)
			: tableCache.get(roll.getMonster().toLowerCase());
		final boolean haveWiki = table != null;

		final Set<Integer> alwaysIds = haveWiki ? table.getAlwaysIds() : Collections.emptySet();
		final Set<Integer> pool = new LinkedHashSet<>();
		if (haveWiki)
		{
			pool.addAll(table.getPool());
			roll.setPalette(table.getPalette());
		}
		else
		{
			pool.addAll(seenDrops.getOrDefault(roll.getMonster().toLowerCase(), Collections.emptySet()));
		}

		// A pet is rolled apart from the main table, so route a pet drop to its own dedicated reel (shown only when
		// the pet actually drops) instead of letting it compete for a main-table reel slot.
		final Set<Integer> petIds = haveWiki ? table.getPetIds() : Collections.<Integer>emptySet();
		final List<ItemStack> mainHits = new ArrayList<>();
		final List<ItemStack> petHits = new ArrayList<>();
		for (ItemStack s : items)
		{
			if (petIds.contains(s.getId()))
			{
				petHits.add(s);
				continue;
			}
			if (alwaysIds.contains(s.getId()))
			{
				continue;
			}
			// The min-value filter only applies to items with a KNOWN (tradeable) price; untradeables return
			// price 0, which is "unknown" not "worthless" — clue scrolls/boxes, pets, fragments must still land.
			final long price = itemManager.getItemPrice(s.getId());
			if (price > 0 && price < config.minItemValue())
			{
				continue;
			}
			mainHits.add(s);
			pool.add(s.getId());
		}
		// Rank main hits so that when the "Max reels" cap trims reels the uniques are kept: uniques first (an item
		// tagged in the monster's bundled "Uniques" set, or — as a fallback — one tinted the "very rare" rarity
		// colour, the same signal as the cha-ching), then rarest-first by drop chance (unknown/varies last), then value.
		final Map<Integer, Double> chances = haveWiki ? table.getIdChance() : Collections.emptyMap();
		final Set<Integer> uniqueIds = haveWiki ? table.getUniqueIds() : Collections.emptySet();
		final Color veryRare = config.colourVeryRare();
		final Map<Integer, Color> palette = roll.getPalette();
		mainHits.sort((a, b) ->
		{
			final boolean ua = isUnique(a.getId(), uniqueIds, veryRare, palette);
			final boolean ub = isUnique(b.getId(), uniqueIds, veryRare, palette);
			if (ua != ub)
			{
				return ua ? -1 : 1;
			}
			final int r = Double.compare(rarityRank(chances.get(a.getId())), rarityRank(chances.get(b.getId())));
			return r != 0 ? r : Long.compare(value(b), value(a));
		});

		final int mainRolls = haveWiki ? table.getMainRolls() : mainHits.size();
		if (Math.max(mainRolls, mainHits.size()) <= 0 && petHits.isEmpty())
		{
			activeRolls.remove(roll);
			return;
		}
		// One slot per kill drawing up to "Max reels" reels. A dedicated pet reel is reserved first (the pet is the
		// headline); the remaining budget draws the main table's rarest hits (a unique always wins), then NOTHING.
		final int maxReels = config.maxReels();
		final int petReelN = Math.min(petHits.size(), maxReels);
		final int mainReelN = Math.min(Math.max(mainRolls, mainHits.size()), maxReels - petReelN);

		pool.add(NOTHING_ID);
		final List<Integer> basePool = new ArrayList<>(pool);
		final List<Integer> petBase = new ArrayList<>(petIds);
		petBase.add(NOTHING_ID);
		final long now = System.currentTimeMillis();
		final int settle = config.settleMs();
		final List<SlotReel> reels = new ArrayList<>();

		final int mainHitCount = Math.min(mainHits.size(), mainReelN);
		for (int i = 0; i < mainHitCount; i++)
		{
			final ItemStack s = mainHits.get(i);
			reels.add(buildReel(basePool, roll.getSpinStartMs(), now, s.getId(), s.getQuantity(), settle));
		}
		for (int i = mainHitCount; i < mainReelN; i++)
		{
			reels.add(buildReel(basePool, roll.getSpinStartMs(), now, NOTHING_ID, 1, settle));
		}
		// Dedicated pet reel(s), appended after the main reels — one per pet actually received.
		for (int i = 0; i < petReelN; i++)
		{
			final ItemStack s = petHits.get(i);
			reels.add(buildReel(petBase, roll.getSpinStartMs(), now, s.getId(), s.getQuantity(), settle));
		}

		roll.setReels(reels);
		// Cha-ching for a pet, or any landed main hit that's a unique — a tagged unique drop, or (fallback) a very
		// rare (rarer than 1/1000) drop tinted that colour. Rarity needs a resolved wiki palette; the seen-drops
		// fallback has none, so on that path it only fires for pets.
		boolean chaChing = !petHits.isEmpty();
		if (!chaChing && haveWiki)
		{
			for (int i = 0; i < mainHitCount; i++)
			{
				if (isUnique(mainHits.get(i).getId(), uniqueIds, veryRare, palette))
				{
					chaChing = true;
					break;
				}
			}
		}
		if (chaChing)
		{
			playUniqueSound();
		}
		log.debug("finalise '{}' mainReels={} petReels={} mainHits={} petHits={} (loot spawned)",
			roll.getMonster(), mainReelN, petReelN, mainHits.size(), petHits.size());
	}

	private SlotReel buildReel(List<Integer> basePool, long spinStartMs, long now, int targetId, int quantity, int settle)
	{
		final List<Integer> symbols = new ArrayList<>(basePool);
		if (!symbols.contains(targetId))
		{
			symbols.add(targetId);
		}
		padTo(symbols, MIN_POOL);
		Collections.shuffle(symbols, random);

		final SlotReel reel = new SlotReel(symbols, spinStartMs, config.spinSpeed());
		reel.land(now, targetId, quantity, settle, MIN_LAND_LOOPS);
		return reel;
	}

	/** Resolve a monster's wiki entries to item ids, rarity colours, guaranteed-drop ids and roll count; cached per monster. */
	private ResolvedTable resolveTable(String monster, List<DropEntry> entries)
	{
		final ResolvedTable existing = tableCache.get(monster.toLowerCase());
		if (existing != null || entries.isEmpty())
		{
			return existing;
		}

		final boolean hideRdt = config.hideRareDropTable();
		final Set<String> nonAlwaysNames = new LinkedHashSet<>();
		final Set<String> anyAlwaysNames = new HashSet<>();
		// Pets are rolled on a separate roll from the main table, so they're kept out of the main pool and
		// roll-count here and land on their own dedicated reel in finaliseRoll (only when the pet actually drops).
		final Set<String> petNames = new LinkedHashSet<>();
		final Set<Integer> rollGroups = new HashSet<>();
		final Map<String, Double> nameChance = new HashMap<>();
		for (DropEntry e : entries)
		{
			if (dropTableService.isPet(e.getName()))
			{
				petNames.add(e.getName());
				nameChance.merge(e.getName(), e.getChance(), LoulettePlugin::rarer);
			}
			else if (e.isAlways())
			{
				anyAlwaysNames.add(e.getName());
			}
			else if (!(hideRdt && e.isRdt()))
			{
				// Skip shared rare/gem/mega drop-table rows; a name shared with a real drop keeps that row's
				// chance/colour, and an item with only rare-table rows drops out of the reel pool entirely.
				nonAlwaysNames.add(e.getName());
				rollGroups.add(e.getRolls());
				nameChance.merge(e.getName(), e.getChance(), LoulettePlugin::rarer);
			}
		}
		anyAlwaysNames.removeAll(nonAlwaysNames);
		anyAlwaysNames.removeAll(petNames);

		final Set<Integer> alwaysIds = new HashSet<>();
		for (String name : anyAlwaysNames)
		{
			final int id = resolveItemId(name);
			if (id > 0)
			{
				alwaysIds.add(id);
			}
		}

		final List<Integer> pool = new ArrayList<>();
		final Map<Integer, Double> idChance = new HashMap<>();
		for (String name : nonAlwaysNames)
		{
			final int id = resolveItemId(name);
			if (id > 0)
			{
				if (!idChance.containsKey(id))
				{
					pool.add(id);
				}
				idChance.merge(id, nameChance.getOrDefault(name, -1.0), LoulettePlugin::rarer);
			}
		}
		final Map<Integer, Color> palette = new HashMap<>();
		for (Map.Entry<Integer, Double> e : idChance.entrySet())
		{
			palette.put(e.getKey(), Rarity.colour(e.getValue(), config));
		}

		// Pet ids stay out of the pool (their reel spins its own pool) but still feed the palette so the pet
		// symbol lands with its rarity colour.
		final Set<Integer> petIds = new LinkedHashSet<>();
		for (String name : petNames)
		{
			final int id = resolveItemId(name);
			if (id > 0)
			{
				petIds.add(id);
				idChance.merge(id, nameChance.getOrDefault(name, -1.0), LoulettePlugin::rarer);
				palette.put(id, Rarity.colour(idChance.get(id), config));
			}
		}

		final Set<Integer> uniqueIds = new HashSet<>();
		for (String name : dropTableService.uniqueNames(monster))
		{
			final int id = resolveItemId(name);
			if (id > 0)
			{
				uniqueIds.add(id);
			}
		}

		// A pet-only non-always table still spins (its pet reel), so it isn't "always only"; but with no main
		// non-always names the main table rolls nothing.
		final boolean alwaysOnly = nonAlwaysNames.isEmpty() && petIds.isEmpty();
		final int mainRolls = nonAlwaysNames.isEmpty() ? 0 : totalRolls(rollGroups);
		final ResolvedTable table = new ResolvedTable(pool, palette, idChance, alwaysIds, uniqueIds, petIds, mainRolls, alwaysOnly);
		tableCache.put(monster.toLowerCase(), table);
		return table;
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		if (event.getGameState() == GameState.LOGIN_SCREEN || event.getGameState() == GameState.HOPPING)
		{
			activeRolls.clear();
			engagedUntil.clear();
			handledDeaths.clear();
			// The tick counter isn't guaranteed monotonic across sessions; a stale claim tick from before a
			// relog/hop could otherwise make the cross-source window reject a fresh kill's loot.
			handledGroundLootTick.clear();
			handledServerLootTick.clear();
			lootDeadlineTick.clear();
		}
	}

	private boolean isEngaged(int index, long now)
	{
		final Long until = engagedUntil.get(index);
		return until != null && until >= now;
	}

	private ActiveRoll findRoll(int npcIndex)
	{
		for (ActiveRoll roll : activeRolls)
		{
			if (roll.getNpcIndex() == npcIndex && !roll.isFinalised())
			{
				return roll;
			}
		}
		return null;
	}

	/** Sort key for "rarest first": a known chance ranks by its value (smaller = rarer); varies/unknown ranks last. */
	private static double rarityRank(Double chance)
	{
		return chance != null && chance > 0 ? chance : Double.MAX_VALUE;
	}

	/** A "unique" drop: tagged in the monster's bundled unique set, or (fallback) tinted the "very rare" colour. */
	private static boolean isUnique(int id, Set<Integer> uniqueIds, Color veryRare, Map<Integer, Color> palette)
	{
		return uniqueIds.contains(id) || veryRare.equals(palette.get(id));
	}

	/** Combine two drop chances, preferring a known fraction over varies/unknown, then the rarer (smaller). */
	private static double rarer(double a, double b)
	{
		if (!(a > 0)) // unknown or varies (NaN)
		{
			return b;
		}
		if (!(b > 0))
		{
			return a;
		}
		return Math.min(a, b);
	}

	/**
	 * How many reels the main table spins. A wiki table is really several sub-tables, each rolled its own
	 * number of times (a superior slayer monster rolls its 3 main rolls plus one independent roll for the
	 * imbued heart/eternal gem; a Gauntlet chest rolls 3 supplies plus one for the seeds), so the total is the
	 * sum of the distinct roll counts, not the most common one. Counting only the biggest sub-table made the
	 * reel shrink to the drops actually received, which spoiled a unique before the reel finished spinning.
	 */
	private static int totalRolls(Set<Integer> rollGroups)
	{
		int total = 0;
		for (int rolls : rollGroups)
		{
			total += rolls;
		}
		return Math.max(1, total);
	}

	private void padTo(List<Integer> symbols, int min)
	{
		if (symbols.isEmpty())
		{
			return;
		}
		int i = 0;
		while (symbols.size() < min)
		{
			symbols.add(symbols.get(i % symbols.size()));
			i++;
		}
	}

	private long value(ItemStack stack)
	{
		return (long) itemManager.getItemPrice(stack.getId()) * Math.max(1, stack.getQuantity());
	}

	private int resolveItemId(String name)
	{
		if (name == null || name.isEmpty())
		{
			return -1;
		}
		if (name.equalsIgnoreCase("Coins"))
		{
			return COINS_ITEM_ID;
		}
		// Prefer the bundled id: it covers untradeables (pets, clue scrolls, boss uniques) that
		// ItemManager.search — which only knows GE-tradeable items — would otherwise drop from the reel.
		final int bundled = dropTableService.itemId(name);
		if (bundled > 0)
		{
			return bundled;
		}
		final List<ItemPrice> results = itemManager.search(name);
		if (results.isEmpty())
		{
			return -1;
		}
		for (ItemPrice p : results)
		{
			if (name.equalsIgnoreCase(p.getName()))
			{
				return p.getId();
			}
		}
		return results.get(0).getId();
	}

	@Provides
	LouletteConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(LouletteConfig.class);
	}
}
