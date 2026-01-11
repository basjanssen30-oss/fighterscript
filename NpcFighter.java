package normal.scripts;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.dreambot.api.methods.container.impl.Inventory;
import org.dreambot.api.methods.container.impl.bank.Bank;
import org.dreambot.api.methods.container.impl.bank.BankLocation;
import org.dreambot.api.methods.interactive.NPCs;
import org.dreambot.api.methods.interactive.Players;
import org.dreambot.api.methods.item.GroundItems;
import org.dreambot.api.methods.map.Tile;
import org.dreambot.api.methods.prayer.Prayer;
import org.dreambot.api.methods.prayer.Prayers;
import org.dreambot.api.methods.walking.impl.Walking;
import org.dreambot.api.script.AbstractScript;
import org.dreambot.api.script.Category;
import org.dreambot.api.script.ScriptManager;
import org.dreambot.api.script.ScriptManifest;
import org.dreambot.api.script.listener.GameTickListener;
import org.dreambot.api.script.listener.HitSplatListener;
import org.dreambot.api.wrappers.interactive.Entity;
import org.dreambot.api.wrappers.interactive.NPC;
import org.dreambot.api.wrappers.items.GroundItem;
import org.dreambot.api.wrappers.items.Item;

import javax.swing.*;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.KeyboardFocusManager;
import java.awt.Window;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.Vector;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@ScriptManifest(
        author = "YourName",
        name = "Fighter Script + Banking + Wiki Loot (Tick-locked Melee Flick)",
        version = 11.2,
        description = "Fight/loot with NPC scanner, banking, wiki loot picker, and reliable melee prayer flick",
        category = Category.COMBAT
)
public class NpcFighter extends AbstractScript {

    // ----------------- Config (via UI) -----------------
    private boolean prayerFlickEnabled = false; // melee only
    private int healthThreshold = 50; // %
    private String npcToAttack = "";
    private boolean buryBones = false;

    private String foodName = "";
    private int restockAmount = 12;
    private BankLocation selectedBank = BankLocation.GRAND_EXCHANGE;

    private final Set<String> lootSetLower = new HashSet<>();
    private boolean lootEnabled = false;

    private Tile fightTile;

    private static final String[] BURYABLE_BONES = {
            "Bones", "Big bones", "Dragon bones", "Babydragon bones", "Superior dragon bones",
            "Jogre bones", "Zogre bones", "Fayrg bones", "Raurg bones", "Ourg bones",
            "Wyrm bones", "Drake bones", "Hydra bones", "Wyvern bones"
    };

    // ---- Flicker components (tick-locked) ----
    private EnemyTracker enemyTracker;
    private PrayerFlicker prayerFlicker;
    private HitSplatListenerImpl hitListener;
    private GameTickListenerImpl tickListener;

    // ---- Tick-driven flick events (timestamped to avoid losing events) ----
    private volatile int flickOnTick = -1;
    private volatile int flickOffTick = -1;
    private int lastAppliedOnTick = -1;
    private int lastAppliedOffTick = -1;

    // ---- HP-drop resync support ----
    private int lastHPPercent = -1;

    // ---- Global game tick counter (since script start) ----
    private int tickCounter = 0;

    // --------------------- helpers ---------------------
    private static int rnd(int min, int max) { return ThreadLocalRandom.current().nextInt(min, max + 1); }

    private static double lognorm() {
        double g = ThreadLocalRandom.current().nextGaussian();
        double m = -0.05, s = 0.40;
        double mult = Math.exp(m + s * g);
        if (mult < 0.65) mult = 0.65;
        if (mult > 1.85) mult = 1.85;
        return mult;
    }

    @SuppressWarnings("unused")
    private boolean isClientActive() {
        try {
            Window w = KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
            return w != null && w.isActive();
        } catch (Throwable t) { return true; }
    }

    private Tile jitter(Tile base, int r) {
        int dx = rnd(-r, r), dy = rnd(-r, r);
        return new Tile(base.getX() + dx, base.getY() + dy, base.getZ());
    }

    private boolean waitUntil(BooleanSupplier cond, int timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (cond.getAsBoolean()) return true;
            sleep(50, 90);
        }
        return cond.getAsBoolean();
    }

    private static String norm(String s) {
        if (s == null) return "";
        String t = s.replace('\u00A0', ' ').trim().toLowerCase(Locale.ROOT);
        return t.replaceAll("\\s+", " ");
    }

    private String safe(String s) { return s == null ? "" : s.trim(); }

    // --------------------- lifecycle ---------------------
    @Override
    public void onStart() {
        fightTile = Players.getLocal() != null ? Players.getLocal().getTile() : null;

        NpcFighterUI ui = new NpcFighterUI();
        ui.showUI();
        waitUntil(ui::isReady, 120_000);
        if (!ui.isReady()) { log("UI timed out; stopping."); stop(); return; }

        prayerFlickEnabled = ui.isPrayerFlickEnabled(); // melee only
        foodName = safe(ui.getSelectedFood());
        healthThreshold = ui.getHealthToEatPercentage();
        npcToAttack = safe(ui.getSelectedNpc());
        buryBones = ui.shouldBuryBones();
        selectedBank = ui.getSelectedBankLocation();
        restockAmount = ui.getRestockAmount();

        lootSetLower.clear();
        String lootCSV = safe(ui.getLootItems());
        if (!lootCSV.isBlank()) {
            Arrays.stream(lootCSV.split(","))
                    .map(NpcFighter::norm).filter(s -> !s.isEmpty())
                    .forEach(lootSetLower::add);
            lootEnabled = !lootSetLower.isEmpty();
        } else lootEnabled = false;

        ui.dispose();

        // Initialize flick components
        enemyTracker = new EnemyTracker();
        prayerFlicker = new PrayerFlicker();

        // Detect initial target
        enemyTracker.detectOrUpdate();

        // Register listeners if enabled
        ScriptManager sm = getScriptManager();
        if (sm != null && prayerFlickEnabled) {
            hitListener = new HitSplatListenerImpl();
            tickListener = new GameTickListenerImpl();
            sm.addListener(hitListener);
            sm.addListener(tickListener);
        }

        // Ensure protect is OFF at start (we enable when engaging / syncing)
        Prayers.toggle(false, Prayer.PROTECT_FROM_MELEE);
        lastHPPercent = Players.getLocal() != null ? Players.getLocal().getHealthPercent() : -1;

        log("Start: NPC=" + npcToAttack
                + " | Food=" + (foodName.isBlank() ? "none" : foodName)
                + " x" + restockAmount + " @ " + selectedBank
                + " | Eat<" + healthThreshold + "%"
                + " | Loot=" + (lootEnabled ? lootSetLower : "none")
                + " | Bones=" + buryBones
                + " | Melee flick=" + (prayerFlickEnabled ? "ON" : "OFF"));
    }

    @Override
    public int onLoop() {

        // Guard: avoid NPEs during login/hops/loading
        final var me = Players.getLocal();
        if (me == null) return 600;

        // Late listener registration if ScriptManager was null in onStart
        if (prayerFlickEnabled && (tickListener == null || hitListener == null)) {
            ScriptManager smNow = getScriptManager();
            if (smNow != null) {
                if (tickListener == null) { tickListener = new GameTickListenerImpl(); smNow.addListener(tickListener); }
                if (hitListener  == null) { hitListener  = new HitSplatListenerImpl();  smNow.addListener(hitListener);  }
            }
        }

        // Restock if out of food and not fighting
        if (!foodName.isBlank() && !me.isInCombat() && Inventory.count(foodName) == 0) {
            if (restockFood()) {
                if (fightTile != null) {
                    Walking.walk(fightTile);
                    // was: equals(fightTile) (too strict)
                    waitUntil(() -> Players.getLocal() != null
                                    && Players.getLocal().distance(fightTile) <= 2,
                            10_000 + rnd(0, 350));
                }
            } else log("Restock failed for " + foodName + ".");
        }

        // Eat if low HP
        if (!foodName.isBlank() && me.getHealthPercent() < healthThreshold) {
            eatFood();
        }

        // Bury bones in inv (only when not in combat / not moving to avoid click chaos)
        if (buryBones && !me.isInCombat() && !me.isMoving()) buryBonesInInventory();

        // Loot if safe
        if (!me.isInCombat()) lootFromGround();

        // Attack new NPC if not in combat
        if (!me.isInCombat()) attackNpc();

        // ----- Apply PRAYER FLICK TOGGLES (actual toggling in loop thread) -----
        if (prayerFlickEnabled && enemyTracker != null && enemyTracker.engaged()) {

            // apply ON event once
            int onT = flickOnTick;
            if (onT != -1 && onT != lastAppliedOnTick) {
                lastAppliedOnTick = onT;
                if (!Prayers.isActive(Prayer.PROTECT_FROM_MELEE)) {
                    // small random delay within tick to humanize (< 120ms)
                    sleep(rnd(25, 90));
                    Prayers.toggle(true, Prayer.PROTECT_FROM_MELEE);
                }
            }

            // apply OFF event once
            int offT = flickOffTick;
            if (offT != -1 && offT != lastAppliedOffTick) {
                lastAppliedOffTick = offT;
                if (Prayers.isActive(Prayer.PROTECT_FROM_MELEE)) {
                    sleep(rnd(15, 70));
                    Prayers.toggle(false, Prayer.PROTECT_FROM_MELEE);
                }
            }

        } else if (prayerFlickEnabled) {
            // Hard off when disengaged
            prayerFlicker.stopFlicking();
        }

        return humanLoopDelay(prayerFlickEnabled);
    }

    @Override
    public void onExit() {
        ScriptManager sm = getScriptManager();
        if (sm != null) {
            if (hitListener != null) sm.removeListener(hitListener);
            if (tickListener != null) sm.removeListener(tickListener);
        }
        Prayers.toggle(false, Prayer.PROTECT_FROM_MELEE);
    }

    // Tighter loop while flicking so the on/off tap happens quickly
    private int humanLoopDelay(boolean flicking) {
        if (flicking) return rnd(120, 240);
        int baseMin = 140, baseMax = 320;
        int base = rnd(baseMin, baseMax);
        int delay = (int) Math.round(base * lognorm()) + rnd(0, 11);
        if (delay < 120) delay = 120;
        if (delay > 900) delay = 900;
        return delay;
    }

    // --------------------- Banking ---------------------
    // NOTE: banking methods intentionally unchanged per your request.

    private boolean openSelectedOrNearestBank() {
        Tile bankTile = selectedBank.getCenter();
        if (Players.getLocal() == null || Players.getLocal().getTile().distance(bankTile) > 7) {
            Walking.walk(bankTile);
            waitUntil(() -> Players.getLocal() != null
                    && Players.getLocal().getTile().distance(bankTile) <= 5, 15_000 + rnd(0, 500));
        }
        if (!Bank.isOpen()) {
            Bank.open();
            waitUntil(Bank::isOpen, 6_000 + rnd(0, 400));
        }
        if (Bank.isOpen()) return true;

        if (Players.getLocal() == null) return false;
        BankLocation nearest = Arrays.stream(BankLocation.values())
                .min(Comparator.comparingDouble(bl -> bl.getCenter().distance(Players.getLocal())))
                .orElse(selectedBank);

        if (nearest != null) {
            Walking.walk(nearest.getCenter());
            waitUntil(() -> Players.getLocal() != null
                    && Players.getLocal().getTile().distance(nearest.getCenter()) <= 5, 15_000 + rnd(0, 500));
            Bank.open();
            waitUntil(Bank::isOpen, 6_000 + rnd(0, 400));
        }
        return Bank.isOpen();
    }

    private boolean depositAllItemsSafe() {
        boolean ok = Bank.depositAllItems();
        sleep(120, 220);
        return ok || Inventory.isEmpty();
    }

    private boolean restockFood() {
        if (foodName.isBlank()) return false;
        if (!openSelectedOrNearestBank()) return false;

        depositAllItemsSafe();

        int target = Math.max(1, Math.min(restockAmount, 28));
        boolean ok = Bank.contains(foodName) && Bank.withdraw(foodName, target);
        if (ok) waitUntil(() -> Inventory.count(foodName) >= target, 4_000 + rnd(0, 300));

        Bank.close();
        waitUntil(() -> !Bank.isOpen(), 2_000 + rnd(0, 250));

        return Inventory.count(foodName) > 0;
    }

    // --------------------- Inventory / Looting ---------------------
    private void buryBonesInInventory() {
        // bury at most 1 bone per loop to avoid long spammy bury streaks
        for (String boneName : BURYABLE_BONES) {
            Item bones = Inventory.get(item -> item != null && boneName.equals(item.getName()));
            if (bones != null && bones.interact("Bury")) {
                sleep(450, 650);
                return;
            }
        }
    }

    private void eatFood() {
        final var me = Players.getLocal();
        if (me == null || foodName.isBlank()) return;

        int beforeHP = me.getHealthPercent();
        int beforeCount = Inventory.count(foodName);

        Item food = Inventory.get(item ->
                item != null && item.getName() != null
                        && item.getName().equalsIgnoreCase(foodName)
                        && item.hasAction("Eat"));
        if (food == null) {
            food = Inventory.get(item -> item != null && item.hasAction("Eat"));
        }
        if (food != null) {
            if (food.interact("Eat")) {
                waitUntil(() -> {
                            var me2 = Players.getLocal();
                            return me2 != null && (me2.getHealthPercent() > beforeHP
                                    || Inventory.count(foodName) < beforeCount);
                        },
                        1_800 + rnd(0, 300));
            }
        }
    }

    private void lootFromGround() {
        if (!lootEnabled || lootSetLower.isEmpty()) return;

        GroundItem gi = GroundItems.closest(g ->
                g != null && g.exists()
                        && g.getName() != null
                        && lootSetLower.contains(norm(g.getName()))
                        && g.canReach());

        if (gi == null) return;

        int beforeCount = Inventory.count(gi.getName());
        if (Inventory.isFull() && beforeCount == 0) return;

        if (gi.interact("Take")) {
            waitUntil(() -> !gi.exists()
                            || Inventory.count(gi.getName()) > beforeCount
                            || Inventory.isFull(),
                    2_000 + rnd(0, 250));
        }
    }

    // --------------------- Combat ---------------------
    private void attackNpc() {
        final var me = Players.getLocal();
        if (me == null) return;
        if (npcToAttack.isBlank()) return;

        NPC target = NPCs.closest(n ->
                n != null
                        && npcToAttack.equalsIgnoreCase(n.getName())
                        && !n.isInCombat()
                        && n.canReach());

        if (target != null) {
            if (ThreadLocalRandom.current().nextDouble() < 0.15) {
                Walking.walk(jitter(target.getTile(), 1));
                waitUntil(() -> target.isOnScreen()
                                || (Players.getLocal() != null && Players.getLocal().distance(target) <= 2),
                        1_250 + rnd(0, 200));
            }
            if (target.interact("Attack")) {
                waitUntil(() -> {
                            var me2 = Players.getLocal();
                            if (me2 == null) return false;
                            return me2.isInCombat()
                                    || (me2.getInteractingCharacter() != null
                                    && me2.getInteractingCharacter().equals(target));
                        },
                        2_000 + rnd(0, 200));
            }
        }
    }

    // --------------------- UI ---------------------
    private static class NpcFighterUI {
        private final JFrame frame = new JFrame("NpcFighter Settings");

        private final JTextField npcField = new JTextField(16);
        private final DefaultComboBoxModel<String> npcModel = new DefaultComboBoxModel<>();
        private final JComboBox<String> npcCombo = new JComboBox<>(npcModel);
        private final JButton scanBtn = new JButton("Scan NPCs");
        private final JButton wikiBtn = new JButton("Fetch loot from Wiki");

        private final JTextField foodField = new JTextField(12);
        private final JComboBox<BankLocation> bankBox = new JComboBox<>(BankLocation.values());
        private final JSlider restockSlider = new JSlider(1, 28, 12);

        private final JTextField lootField = new JTextField(18);
        private final JCheckBox flickBox = new JCheckBox("Enable melee prayer flick");
        private final JCheckBox buryBox = new JCheckBox("Bury bones automatically");
        private final JSlider hpSlider = new JSlider(10, 90, 50);
        private final JButton startButton = new JButton("Start");

        private volatile boolean ready = false;

        public NpcFighterUI() {
            frame.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
            frame.setAlwaysOnTop(true);

            npcCombo.setPrototypeDisplayValue("XXXXXXXXXXXXXXXXXXXX");
            npcCombo.setMaximumRowCount(12);
            bankBox.setMaximumRowCount(12);
            restockSlider.setMajorTickSpacing(5);
            restockSlider.setPaintTicks(true);
            restockSlider.setPaintLabels(true);

            JPanel p = new JPanel(new GridBagLayout());
            GridBagConstraints c = new GridBagConstraints();
            c.insets = new Insets(6, 6, 6, 6);
            c.fill = GridBagConstraints.HORIZONTAL;

            c.gridx = 0; c.gridy = 0; p.add(new JLabel("NPC (manual):"), c);
            c.gridx = 1; p.add(npcField, c);

            c.gridx = 0; c.gridy++;
            p.add(new JLabel("NPC (scan & pick):"), c);
            JPanel scanRow = new JPanel(new BorderLayout(6, 0));
            scanRow.add(npcCombo, BorderLayout.CENTER);
            JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
            btns.add(scanBtn);
            btns.add(wikiBtn);
            scanRow.add(btns, BorderLayout.EAST);
            c.gridx = 1; p.add(scanRow, c);

            c.gridx = 0; c.gridy++;
            p.add(new JLabel("Food name (typed):"), c);
            c.gridx = 1; p.add(foodField, c);

            c.gridx = 0; c.gridy++;
            p.add(new JLabel("Bank location:"), c);
            c.gridx = 1; p.add(bankBox, c);

            c.gridx = 0; c.gridy++;
            p.add(new JLabel("Restock amount (1–28):"), c);
            c.gridx = 1; p.add(restockSlider, c);

            c.gridx = 0; c.gridy++;
            p.add(new JLabel("Loot (comma-separated):"), c);
            c.gridx = 1; p.add(lootField, c);

            c.gridx = 0; c.gridy++;
            p.add(new JLabel("Eat below HP%:"), c);
            c.gridx = 1;
            hpSlider.setMajorTickSpacing(10);
            hpSlider.setPaintTicks(true);
            hpSlider.setPaintLabels(true);
            p.add(hpSlider, c);

            c.gridx = 0; c.gridy++;
            p.add(flickBox, c);

            c.gridx = 0; c.gridy++;
            p.add(buryBox, c);

            c.gridx = 0; c.gridy++;
            c.gridwidth = 2;
            p.add(startButton, c);

            scanBtn.addActionListener(e -> scanNearbyNpcs());
            wikiBtn.addActionListener(e -> fetchLootFromWiki());
            startButton.addActionListener(e -> ready = true);

            frame.setContentPane(p);
            frame.pack();
            frame.setLocationRelativeTo(null);

            SwingUtilities.invokeLater(this::scanNearbyNpcs);
        }

        private void scanNearbyNpcs() {
            npcModel.removeAllElements();
            if (Players.getLocal() == null) return;

            TreeSet<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            NPCs.all(n ->
                    n != null
                            && n.getName() != null
                            && n.hasAction("Attack")
                            && !n.isInCombat()
                            && n.canReach()
                            && n.getTile() != null
                            && Players.getLocal() != null
                            && n.getTile().distance(Players.getLocal()) <= 20
            ).forEach(n -> names.add(n.getName()));

            if (names.isEmpty()) {
                npcModel.addElement("<none found>");
            } else {
                for (String s : names) npcModel.addElement(s);
                npcCombo.setSelectedIndex(0);
            }
        }

        // ---- Wiki fetch button handler ----
        private void fetchLootFromWiki() {
            String npc = getSelectedNpc();
            npc = npc == null ? "" : npc.trim();
            if (npc.isEmpty() || npc.equals("<none found>")) {
                JOptionPane.showMessageDialog(frame, "Choose an NPC first (scan or type).");
                return;
            }
            final String npcName = npc;

            new Thread(() -> {
                try {
                    List<String> drops = queryWikiDrops(npcName);
                    final boolean exists = drops.isEmpty() && npcExistsByName(npcName);

                    SwingUtilities.invokeLater(() -> {
                        if (drops.isEmpty()) {
                            JOptionPane.showMessageDialog(
                                    frame,
                                    exists
                                            ? "The wiki lists no item drops for \"" + npcName + "\"."
                                            : "Couldn't find that NPC on the wiki: \"" + npcName + "\"."
                            );
                            return;
                        }

                        JList<String> list = new JList<>(new Vector<>(drops));
                        list.setVisibleRowCount(14);
                        list.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
                        JScrollPane sp = new JScrollPane(list);

                        int res = JOptionPane.showConfirmDialog(
                                frame, sp,
                                "Select loot to add (" + npcName + ")",
                                JOptionPane.OK_CANCEL_OPTION,
                                JOptionPane.PLAIN_MESSAGE
                        );
                        if (res == JOptionPane.OK_OPTION) {
                            List<String> chosen = list.getSelectedValuesList();
                            if (!chosen.isEmpty()) {
                                LinkedHashSet<String> merged = new LinkedHashSet<>();
                                String existing = lootField.getText();
                                if (existing != null && !existing.trim().isEmpty()) {
                                    Arrays.stream(existing.split(","))
                                            .map(String::trim)
                                            .filter(s -> !s.isEmpty())
                                            .forEach(merged::add);
                                }
                                for (String s : chosen) merged.add(s);
                                lootField.setText(String.join(", ", merged));
                            }
                        }
                    });
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() ->
                            JOptionPane.showMessageDialog(
                                    frame,
                                    "Failed to fetch drops:\n" + ex.getMessage(),
                                    "Wiki error",
                                    JOptionPane.ERROR_MESSAGE
                            ));
                }
            }, "WikiFetchThread").start();
        }

        // ---------- Wiki helpers ----------
        private static String buildUrl(String base, Map<String, String> params) throws Exception {
            StringBuilder sb = new StringBuilder(base).append("?");
            boolean first = true;
            for (Map.Entry<String, String> e : params.entrySet()) {
                if (!first) sb.append("&");
                first = false;
                sb.append(URLEncoder.encode(e.getKey(), "UTF-8"))
                        .append("=")
                        .append(URLEncoder.encode(e.getValue(), "UTF-8"));
            }
            return sb.toString();
        }

        private static String httpGet(String url) throws Exception {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "NpcFighter/11.2 (DreamBot) Java");
            conn.setRequestProperty("Accept", "application/json");
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(12000);
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                String body = sb.toString();
                if (code < 200 || code >= 300) throw new Exception("HTTP " + code + " from wiki: " + body);
                return body;
            }
        }

        private static boolean npcExistsByName(String npcName) throws Exception {
            final String base = "https://oldschool.runescape.wiki/api.php";
            String title = npcName.trim().replace(' ', '_');

            Map<String, String> p = new LinkedHashMap<>();
            p.put("action", "query");
            p.put("format", "json");
            p.put("formatversion", "2");
            p.put("origin", "*");
            p.put("titles", title);

            String url = buildUrl(base, p);
            JsonObject root = JsonParser.parseString(httpGet(url)).getAsJsonObject();
            JsonObject query = root.getAsJsonObject("query");
            if (query == null) return false;
            JsonArray pages = query.getAsJsonArray("pages");
            if (pages == null || pages.size() == 0) return false;
            JsonObject page = pages.get(0).getAsJsonObject();
            return !page.has("missing") || !page.get("missing").getAsBoolean();
        }

        private static List<String> queryWikiDrops(String npcName) throws Exception {
            String nLower = npcName.toLowerCase(Locale.ROOT).trim().replace("'", "''");

            List<String> exact = cargoDropQueryNpcOnly(nLower, "exact");
            if (!exact.isEmpty()) return exact;

            List<String> prefix = cargoDropQueryNpcOnly(nLower, "prefix");
            if (!prefix.isEmpty()) return prefix;

            List<String> contains = cargoDropQueryNpcOnly(nLower, "contains");
            if (!contains.isEmpty()) return contains;

            return queryWikiDropsViaParse(npcName);
        }

        private static List<String> cargoDropQueryNpcOnly(String nLower, String mode) throws Exception {
            final String base = "https://oldschool.runescape.wiki/api.php";
            String where;
            switch (mode) {
                case "exact":   where = "LOWER(nd.npc)='" + nLower + "'"; break;
                case "prefix":  where = "LOWER(nd.npc) LIKE '" + nLower + "%' OR LOWER(nd.npc) LIKE '" + nLower + " %'"; break;
                default:        where = "LOWER(nd.npc) LIKE '%" + nLower + "%'"; break;
            }

            Map<String, String> p = new LinkedHashMap<>();
            p.put("action", "cargoquery");
            p.put("format", "json");
            p.put("formatversion", "2");
            p.put("origin", "*");
            p.put("tables", "npc_drops=nd");
            p.put("fields", "nd.item=item");
            p.put("where", where);
            p.put("group_by", "nd.item");
            p.put("limit", "max");

            String url = buildUrl(base, p);
            return parseCargoItemNames(httpGet(url));
        }

        private static List<String> parseCargoItemNames(String json) {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            JsonArray arr = root.has("cargoquery") ? root.getAsJsonArray("cargoquery") : new JsonArray();

            LinkedHashSet<String> out = new LinkedHashSet<>();
            for (JsonElement el : arr) {
                JsonObject row = el.getAsJsonObject();
                JsonObject title = row.has("title") && row.get("title").isJsonObject()
                        ? row.getAsJsonObject("title") : null;
                if (title == null) continue;
                String item = title.has("item") ? title.get("item").getAsString() : null;
                if (item == null) continue;
                if ("nothing".equalsIgnoreCase(item)) continue;
                out.add(item);
            }
            return new ArrayList<>(out);
        }

        private static List<String> queryWikiDropsViaParse(String npcName) throws Exception {
            final String base = "https://oldschool.runescape.wiki/api.php";

            Map<String, String> pSec = new LinkedHashMap<>();
            pSec.put("action", "parse");
            pSec.put("format", "json");
            pSec.put("formatversion", "2");
            pSec.put("origin", "*");
            pSec.put("page", npcName.trim());
            pSec.put("prop", "sections");

            String urlSec = buildUrl(base, pSec);
            JsonObject secRoot = JsonParser.parseString(httpGet(urlSec)).getAsJsonObject();
            JsonObject parse = secRoot.getAsJsonObject("parse");
            if (parse == null) return Collections.emptyList();
            JsonArray sections = parse.getAsJsonArray("sections");

            List<Integer> dropSectionIndexes = new ArrayList<>();
            for (JsonElement se : sections) {
                JsonObject so = se.getAsJsonObject();
                String line = so.has("line") ? so.get("line").getAsString() : "";
                if (line.toLowerCase(Locale.ROOT).contains("drop")) {
                    int idx = so.has("index") ? Integer.parseInt(so.get("index").getAsString()) : -1;
                    if (idx > 0) dropSectionIndexes.add(idx);
                }
            }

            LinkedHashSet<String> titles = new LinkedHashSet<>();

            if (!dropSectionIndexes.isEmpty()) {
                for (int idx : dropSectionIndexes) {
                    Map<String, String> pLinks = new LinkedHashMap<>();
                    pLinks.put("action", "parse");
                    pLinks.put("format", "json");
                    pLinks.put("formatversion", "2");
                    pLinks.put("origin", "*");
                    pLinks.put("page", npcName.trim());
                    pLinks.put("prop", "links");
                    pLinks.put("section", String.valueOf(idx));

                    String urlLinks = buildUrl(base, pLinks);
                    JsonObject linksRoot = JsonParser.parseString(httpGet(urlLinks)).getAsJsonObject();
                    JsonObject parseLinks = linksRoot.getAsJsonObject("parse");
                    if (parseLinks == null || !parseLinks.has("links")) continue;

                    JsonArray links = parseLinks.getAsJsonArray("links");
                    for (JsonElement le : links) {
                        JsonObject lo = le.getAsJsonObject();
                        int ns = lo.has("ns") ? lo.get("ns").getAsInt() : -1;
                        String title = lo.has("title") ? lo.get("title").getAsString() : null;
                        if (ns != 0 || title == null) continue;
                        String t = htmlUnescape(title.trim());
                        if (t.isEmpty() || t.equalsIgnoreCase("Nothing")) continue;
                        titles.add(t);
                    }
                }
                if (!titles.isEmpty()) return new ArrayList<>(titles);
            }

            Map<String, String> pHtml = new LinkedHashMap<>();
            pHtml.put("action", "parse");
            pHtml.put("format", "json");
            pHtml.put("formatversion", "2");
            pHtml.put("origin", "*");
            pHtml.put("page", npcName.trim());
            pHtml.put("prop", "text");
            String urlHtml = buildUrl(base, pHtml);
            JsonObject htmlRoot = JsonParser.parseString(httpGet(urlHtml)).getAsJsonObject();
            JsonObject parsed = htmlRoot.getAsJsonObject("parse");
            if (parsed == null || !parsed.has("text")) return Collections.emptyList();
            String html = parsed.get("text").getAsString();
            if (html == null || html.isEmpty()) return Collections.emptyList();

            String lower = html.toLowerCase(Locale.ROOT);
            int dropsH2 = lower.indexOf("id=\"drops\"");
            if (dropsH2 == -1) {
                int idx100 = lower.indexOf("id=\"100%_drops\"");
                int idxTert = lower.indexOf("id=\"tertiary\"");
                int idxRare = lower.indexOf("id=\"rare_drop_table\"");
                dropsH2 = Math.max(Math.max(idx100, idxTert), idxRare);
                if (dropsH2 == -1) return Collections.emptyList();
            }
            int from = html.lastIndexOf("<h", dropsH2);
            if (from < 0) from = dropsH2;
            int to = lower.indexOf("<h2", dropsH2 + 10);
            if (to == -1) to = html.length();
            String dropsSection = html.substring(from, to);

            Pattern link = Pattern.compile("<a\\s+[^>]*title=\"([^\"]+)\"[^>]*>");
            Matcher m = link.matcher(dropsSection);
            while (m.find()) {
                String title = m.group(1);
                if (title == null) continue;
                String t = htmlUnescape(title.trim());
                if (t.isEmpty()) continue;
                if (t.equalsIgnoreCase("Nothing")) continue;
                if (t.startsWith("File:") || t.startsWith("Category:") || t.startsWith("Template:")) continue;
                if (t.startsWith("Edit section")) continue;
                titles.add(t);
            }
            return new ArrayList<>(titles);
        }

        private static String htmlUnescape(String s) {
            if (s == null || s.isEmpty()) return s;
            Pattern p = Pattern.compile("&#(\\d+);");
            Matcher m = p.matcher(s);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                int cp = Integer.parseInt(m.group(1));
                m.appendReplacement(sb, Character.toString((char) cp));
            }
            m.appendTail(sb);
            return sb.toString()
                    .replace("&amp;", "&")
                    .replace("&quot;", "\"")
                    .replace("&apos;", "'")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">");
        }

        public void showUI() { frame.setVisible(true); }
        public void dispose() { frame.dispose(); }
        public boolean isReady() { return ready; }

        public boolean isPrayerFlickEnabled() { return flickBox.isSelected(); }
        public boolean shouldBuryBones() { return buryBox.isSelected(); }
        public String getSelectedFood() { return foodField.getText(); }
        public int getHealthToEatPercentage() { return hpSlider.getValue(); }
        public String getSelectedNpc() {
            Object sel = npcCombo.getSelectedItem();
            String fromScan = sel == null ? "" : sel.toString();
            if (!fromScan.isBlank() && !fromScan.equals("<none found>")) return fromScan;
            return npcField.getText();
        }
        public String getLootItems() { return lootField.getText(); }
        public BankLocation getSelectedBankLocation() {
            Object x = bankBox.getSelectedItem();
            return x instanceof BankLocation ? (BankLocation) x : BankLocation.GRAND_EXCHANGE;
        }
        public int getRestockAmount() { return restockSlider.getValue(); }
    }

    // =====================================================================
    // ================ TICK-LOCKED MELEE FLICKER (no Client calls) =========
    // =====================================================================

    private enum EnemyAttackSpeed {
        FAST(2), MEDIUM(4), SLOW(6), VERY_SLOW(8);
        private final int ticks;
        EnemyAttackSpeed(int t){ this.ticks = t; }
        public int getTicks(){ return ticks; }
    }

    private static class EnemyAttackSpeedMapping {
        public static EnemyAttackSpeed getAttackSpeedForEnemy(String name){
            if (name == null) return EnemyAttackSpeed.MEDIUM;
            String n = name.toLowerCase(Locale.ROOT);
            switch (n){
                case "moss giant":
                case "hill giant":
                case "ice giant":
                case "guard":
                case "knight of ardougne":
                case "lesser demon":
                case "greater demon":
                    return EnemyAttackSpeed.SLOW;      // 6t
                case "green dragon":
                case "blue dragon":
                case "black dragon":
                case "brutal green dragon":
                    return EnemyAttackSpeed.MEDIUM;    // 4t
                case "goblin":
                case "man":
                case "woman":
                case "thug":
                case "skeleton":
                case "zombie":
                    return EnemyAttackSpeed.MEDIUM;    // 4t
                default:
                    return EnemyAttackSpeed.MEDIUM;    // safe fallback
            }
        }
    }

    private class EnemyTracker {
        private NPC enemy;
        private EnemyAttackSpeed aspd = EnemyAttackSpeed.MEDIUM;
        private boolean synced = false;

        // animation edge detection
        private int lastAnim = -1;
        private boolean lastAnimating = false;

        // tick-locked schedule
        private int lastSyncTick = -1; // in units of tickCounter

        public void detectOrUpdate(){
            if (Players.getLocal() == null) { enemy = null; synced = false; return; }
            Entity inter = Players.getLocal().getInteractingCharacter();
            NPC cur = (inter instanceof NPC) ? (NPC) inter : null;

            if (cur == null || !cur.exists()){
                if (enemy != null){ reset(); }
                enemy = null;
                return;
            }
            if (!cur.equals(enemy)){
                enemy = cur;
                aspd = EnemyAttackSpeedMapping.getAttackSpeedForEnemy(enemy.getName());
                reset();
                log("Enemy -> " + enemy.getName() + " (" + aspd.getTicks() + "t)");
            }
        }

        public void onTick(){
            if (enemy == null || Players.getLocal() == null) return;

            int anim = enemy.getAnimation();
            boolean animating = anim != -1;
            boolean animPulse = animating && (!lastAnimating || anim != lastAnim);

            if (!synced && animPulse){
                lastSyncTick = tickCounter;
                synced = true;
            }

            if (synced){
                int speed = aspd.getTicks();
                if (lastSyncTick == -1) { lastSyncTick = tickCounter; }

                int delta = tickCounter - lastSyncTick;

                // Schedule ON then OFF on precise ticks.
                if (delta == speed - 1){
                    flickOnTick = tickCounter;
                } else if (delta == speed){
                    flickOffTick = tickCounter;
                    lastSyncTick = tickCounter;
                }
            }

            lastAnim = anim;
            lastAnimating = animating;
        }

        public void resyncNow(){
            lastSyncTick = tickCounter;
            synced = true;
        }

        public void reset(){
            synced = false;
            lastSyncTick = -1;
            lastAnim = -1;
            lastAnimating = false;
            // do not clear timestamps here; let loop consume what it has
        }

        public boolean engaged(){
            if (enemy == null || !enemy.exists() || Players.getLocal() == null) return false;
            if (!Players.getLocal().isInCombat()) return false;
            Entity inter = Players.getLocal().getInteractingCharacter();
            return inter != null && inter.equals(enemy);
        }

        public boolean isSynced(){ return synced; }
    }

    private class GameTickListenerImpl implements GameTickListener {
        @Override public void onGameTick(){
            tickCounter++;

            // HP-drop resync (works even if hitsplat callback didn't fire)
            if (Players.getLocal() != null) {
                int hp = Players.getLocal().getHealthPercent();
                if (lastHPPercent >= 0 && hp < lastHPPercent && !Prayers.isActive(Prayer.PROTECT_FROM_MELEE)) {
                    if (enemyTracker != null) enemyTracker.resyncNow();
                }
                lastHPPercent = hp;
            }

            if (!prayerFlickEnabled) return;

            if (enemyTracker != null){
                enemyTracker.detectOrUpdate();
                if (enemyTracker.engaged()){
                    enemyTracker.onTick();
                } else {
                    // disengage: request hard off
                    if (Prayers.isActive(Prayer.PROTECT_FROM_MELEE)) {
                        flickOffTick = tickCounter; // force an off event
                    }
                }
            }
        }
    }

    private class HitSplatListenerImpl implements HitSplatListener {
        @Override
        public void onHitSplatAdded(Entity entity, int type, int damage, int id, int special, int gameCycle){
            if (!prayerFlickEnabled || entity == null) return;
            if (entity.equals(Players.getLocal())
                    && !Prayers.isActive(Prayer.PROTECT_FROM_MELEE)
                    && enemyTracker != null && !enemyTracker.isSynced()){
                enemyTracker.resyncNow();
            }
        }
    }

    private class PrayerFlicker {
        public void stopFlicking(){
            // clear event consumption markers so we don't replay old events
            lastAppliedOnTick = -1;
            lastAppliedOffTick = -1;

            if (Prayers.isActive(Prayer.PROTECT_FROM_MELEE)){
                Prayers.toggle(false, Prayer.PROTECT_FROM_MELEE);
            }
        }
    }
}
