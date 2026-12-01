package fr.maxlego08.zauctionhouse.dialog;

import ai.resourcepack.dialogs.api.ClickContext;
import ai.resourcepack.dialogs.api.DialogContainer;
import ai.resourcepack.dialogs.api.DialogEngine;
import ai.resourcepack.dialogs.api.DialogEngineAPI;
import ai.resourcepack.dialogs.api.event.DialogOpenEvent;
import fr.maxlego08.menu.api.engine.InventoryEngine;
import fr.maxlego08.menu.api.event.FastEvent;
import fr.maxlego08.menu.api.event.events.PlayerOpenInventoryEvent;
import fr.maxlego08.zauctionhouse.ZAuctionPlugin;
import fr.maxlego08.zauctionhouse.api.cache.PlayerCacheKey;
import fr.maxlego08.zauctionhouse.api.inventories.Inventories;
import fr.maxlego08.zauctionhouse.api.item.Item;
import fr.maxlego08.zauctionhouse.api.item.ItemStatus;
import fr.maxlego08.zauctionhouse.api.item.StorageType;
import fr.maxlego08.zauctionhouse.api.item.items.AuctionItem;
import fr.maxlego08.zauctionhouse.api.messages.Message;
import fr.maxlego08.zauctionhouse.api.services.result.RemoveFailReason;
import fr.maxlego08.zauctionhouse.api.utils.Permission;
import fr.maxlego08.zauctionhouse.buttons.list.ListedItemsButton;
import fr.maxlego08.zauctionhouse.utils.MessageUtils;
import fr.maxlego08.zauctionhouse.utils.ShulkerHelper;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.block.ShulkerBox;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;

import java.math.BigDecimal;
import java.text.BreakIterator;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class AuctionHouseDialog extends MessageUtils implements Listener {

    public static final String ID = "menu2:ah";
    private static final String SHULKER_PAGE = "page_2";
    private static final int PAGE_SIZE = 20;
    private static final int SHULKER_CONTENTS = PAGE_SIZE + 1;
    private static final BigDecimal THOUSAND = BigDecimal.valueOf(1000);

    private final ZAuctionPlugin plugin;
    private final DialogEngineAPI dialogs;
    private final ListedItemsButton listingActions;
    private final Map<UUID, Boolean> returning = new ConcurrentHashMap<>();
    private final Map<UUID, View> views = new ConcurrentHashMap<>();
    private final Set<Integer> pendingReturns = ConcurrentHashMap.newKeySet();

    public AuctionHouseDialog(ZAuctionPlugin plugin) {
        this.plugin = plugin;
        this.dialogs = DialogEngine.api();
        this.listingActions = new ListedItemsButton(plugin, -1);
        for (int slot = 0; slot < PAGE_SIZE; slot++) {
            dialogs.registerContainer(plugin, "zah_market_" + slot, container(slot));
        }
        dialogs.registerContainer(plugin, "zah_preview", container(PAGE_SIZE));
        dialogs.registerContainer(plugin, "zah_shulker_contents", container(SHULKER_CONTENTS));
        dialogs.registerAction(plugin, "zauction:ah", this::click);
        Bukkit.getPluginManager().registerEvents(this, plugin);
        plugin.getInventoriesLoader().getInventoryManager().registerFastEvent(plugin, new FastEvent() {
            @Override
            public void onPlayerOpenInventory(PlayerOpenInventoryEvent event) {
                onMarketInventoryOpen(event);
            }
        });
    }

    public boolean open(Player player, int page) {
        return open(player, MarketPage.MARKET, page);
    }

    private boolean open(Player player, MarketPage view, int page) {
        if (!available(player)) return false;
        if (view != MarketPage.MARKET && !dialogs.hasPage(ID, view.tab)) return false;
        if (player.getOpenInventory().getTopInventory().getHolder() instanceof InventoryEngine) {
            player.closeInventory();
        }
        Map<String, String> values = Map.of("zah_page", Integer.toString(page), "zah_view", view.name());
        return view == MarketPage.MARKET ? dialogs.open(player, ID, values)
                : dialogs.openPage(player, ID, view.tab, values);
    }

    public boolean available(Player player) {
        return player.isOnline() && canUse(player) && dialogs.canOpen(player, ID);
    }

    @EventHandler(ignoreCancelled = true)
    public void onMarketInventoryOpen(PlayerOpenInventoryEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        if (event.isCancelled() || Boolean.TRUE.equals(returning.get(id))
                || event.getInventory().getPlugin() != plugin || !available(player)) return;
        var manager = plugin.getInventoriesLoader().getInventoryManager();
        String file = event.getInventory().getFileName();
        MarketPage view;
        if (Inventories.AUCTION.getFileName().equals(file)) view = MarketPage.MARKET;
        else if (Inventories.SELLING_ITEMS.getFileName().equals(file)) view = MarketPage.MINE;
        else if (Inventories.EXPIRED_ITEMS.getFileName().equals(file)) view = MarketPage.EXPIRED;
        else return;
        if (view != MarketPage.MARKET && !dialogs.hasPage(ID, view.tab)) return;

        event.setCancelled(true);
        if (returning.putIfAbsent(id, false) != null) return;
        int page = view == MarketPage.MARKET
                ? plugin.getAuctionManager().getCache(player).get(PlayerCacheKey.CURRENT_PAGE, event.getPage())
                : event.getPage();
        var target = event.getInventory();
        var history = new ArrayList<>(event.getOldInventories());
        plugin.getScheduler().runAtEntityLater(player, () -> {
            try {
                if (!open(player, view, page) && player.isOnline() && !plugin.isShuttingDown()) {
                    returning.put(id, true);
                    manager.openInventory(player, target, page, history);
                }
            } finally {
                returning.remove(id);
            }
        }, () -> returning.remove(id), 1L);
    }

    private DialogContainer container(int slot) {
        return new DialogContainer() {
            @Override
            public Inventory inventory(Player viewer) {
                View view = views.get(viewer.getUniqueId());
                return view == null ? null : view.slots()[slot];
            }

            @Override
            public boolean mayTake(Player viewer, int slot, ItemStack stack) {
                return false;
            }

            @Override
            public boolean mayPlace(Player viewer, int slot, ItemStack stack) {
                return false;
            }
        };
    }

    @EventHandler(ignoreCancelled = true)
    public void onOpen(DialogOpenEvent event) {
        if (!ID.equals(event.getDialogId())) return;
        Player player = event.getPlayer();
        if (!canUse(player)) {
            event.setCancelled(true);
            return;
        }

        Map<String, String> values = event.values();
        String pageId = event.getPageId();
        if (pageMatches(pageId, SHULKER_PAGE) || pageMatches(pageId, "shulker_preview")) {
            values.put("zah_shulker_preview", "true");
            Item selected = currentItem(player, MarketPage.MARKET, number(values.get("zah_selected"), -1));
            populateShulker(player, values, selected);
            return;
        }
        values.remove("zah_shulker_preview");
        MarketPage view = MarketPage.forPage(pageId);
        var manager = plugin.getAuctionManager();
        var cache = manager.getCache(player);
        if (view != MarketPage.from(values.get("zah_view"))) {
            values.put("zah_page", Integer.toString(view == MarketPage.MARKET ? cache.get(PlayerCacheKey.CURRENT_PAGE, 1) : 1));
            values.remove("zah_selected");
        }
        values.put("zah_view", view.name());
        int requested = number(values.get("zah_page"), 1);
        int pages;
        int page;
        List<Item> items;
        if (view == MarketPage.MARKET) {
            var ids = manager.getItemIdsListedForSale(player);
            pages = pageCount(ids.size());
            page = Math.clamp(requested, 1, pages);
            items = manager.resolveItemsForPage(StorageType.LISTED, ids, page - 1, PAGE_SIZE).stream()
                    .filter(Item::isActivelyListed).toList();
            cache.set(PlayerCacheKey.CURRENT_PAGE, page);
        } else {
            var owned = (view == MarketPage.MINE ? manager.getPlayerSellingItems(player) : manager.getExpiredItems(player))
                    .stream().filter(view::isAvailable).toList();
            pages = pageCount(owned.size());
            page = Math.clamp(requested, 1, pages);
            int start = (page - 1) * PAGE_SIZE;
            items = owned.subList(start, Math.min(start + PAGE_SIZE, owned.size()));
        }
        int selectedId = number(values.get("zah_selected"), -1);

        Inventory[] slots = new Inventory[SHULKER_CONTENTS + 1];
        Item selected = null;
        ItemStack selectedStack = null;

        var compactPrice = NumberFormat.getCompactNumberInstance(Locale.US, NumberFormat.Style.SHORT);
        compactPrice.setMaximumFractionDigits(1);
        compactPrice.setMinimumFractionDigits(1);
        for (int slot = 0; slot < PAGE_SIZE; slot++) {
            values.remove("zah_slot_" + slot);
            String priceKey = "zah_listing_price_" + slot;
            values.put(priceKey, "");
            if (slot >= items.size()) continue;
            Item item = items.get(slot);
            ItemStack stack = view == MarketPage.MARKET ? item.buildItemStack(player) : item.buildItemStack(player, List.of());
            if (stack == null || stack.getType().isAir()) continue;
            slots[slot] = display(stack);
            values.put("zah_slot_" + slot, Integer.toString(item.getId()));
            if (view == MarketPage.MARKET) values.put(priceKey, formatListingPrice(item.getPrice(), compactPrice));
            if (view == MarketPage.MARKET && (selected == null || item.getId() == selectedId)) {
                selected = item;
                selectedStack = stack;
            }
        }

        values.put("zah_page", Integer.toString(page));
        values.put("zah_pages", Integer.toString(pages));
        values.put("zah_page_label", page + " / " + pages);
        String query = cache.get(PlayerCacheKey.SEARCH_QUERY, "");
        values.put("zah_search", query.isBlank() ? "Search" : dialogs.escape(shortText(query, 15)));
        var sortConfig = plugin.getConfiguration().getSort();
        var sort = cache.get(PlayerCacheKey.ITEM_SORT, sortConfig.defaultSort());
        values.put("zah_sort", switch (sort) {
            case DECREASING_DATE -> "Latest";
            case ASCENDING_DATE -> "Oldest";
            case DECREASING_PRICE -> "High $";
            case ASCENDING_PRICE -> "Low $";
        });

        values.put("zah_has_selection", selected == null ? "0" : "1");
        values.put("zah_can_preview_shulker", Boolean.toString(
                singleShulker(selected) != null && canPreviewShulker(player)));
        if (selected == null) {
            values.put("zah_selected", "-1");
            values.put("zah_name", "No listings");
            values.put("zah_count", "");
            values.put("zah_seller", "-");
            values.put("zah_price", "-");
            values.put("zah_time", "-");
            values.put("zah_buy", "");
        } else {
            slots[PAGE_SIZE] = display(selectedStack.clone());
            values.put("zah_selected", Integer.toString(selected.getId()));
            values.put("zah_name", dialogs.escape(shortText(itemName(selectedStack), 18)));
            values.put("zah_count", "x" + selectedStack.getAmount());
            values.put("zah_seller", dialogs.escape(selected.getSellerName()));
            values.put("zah_price", selected.getPrice().stripTrailingZeros().toPlainString());
            values.put("zah_time", remainingTime(selected));
            values.put("zah_buy", selected.getSellerUniqueId().equals(player.getUniqueId()) ? "Remove listing" : "Buy");
        }
        views.put(player.getUniqueId(), new View(slots));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        views.remove(event.getPlayer().getUniqueId());
        returning.remove(event.getPlayer().getUniqueId());
    }

    private void click(ClickContext context, String argument) {
        Player player = context.viewer();
        if (!ID.equals(context.dialogId()) || !canUse(player)) return;

        var manager = plugin.getAuctionManager();
        var cache = manager.getCache(player);
        MarketPage view = MarketPage.from(context.get("zah_view"));
        int page = number(context.get("zah_page"), 1);
        String[] args = argument.split(" ", 2);
        if ("true".equals(context.get("zah_shulker_preview"))) {
            if ("shulker-back".equals(args[0])) {
                context.set("zah_shulker_preview", null);
                context.page(view.tab);
            }
            return;
        }
        switch (args[0]) {
            case "previous" -> redraw(context, Math.max(1, page - 1), -1);
            case "next" -> redraw(context, Math.min(number(context.get("zah_pages"), 1), page + 1), -1);
            case "select" -> {
                if (view != MarketPage.MARKET) return;
                int slot = args.length == 2 ? number(args[1], -1) : -1;
                if (slot < 0 || slot >= PAGE_SIZE) return;
                int id = number(context.get("zah_slot_" + slot), -1);
                if (id != -1 && openShulker(context, id)) return;
                redraw(context, page, id == -1 ? number(context.get("zah_selected"), -1) : id);
            }
            case "shulker" -> {
                int selected = number(context.get("zah_selected"), -1);
                if (selected != -1 && wasShown(context, selected) && openShulker(context, selected)) return;
                redraw(context, page, selected);
            }
            case "sort" -> {
                if (view != MarketPage.MARKET) return;
                var config = plugin.getConfiguration().getSort();
                cache.set(PlayerCacheKey.ITEM_SORT, cache.get(PlayerCacheKey.ITEM_SORT, config.defaultSort()).next());
                manager.clearPlayerCache(player, PlayerCacheKey.ITEMS_LISTED, PlayerCacheKey.ITEMS_SEARCH);
                redraw(context, 1, -1);
            }
            case "category" -> {
                if (view != MarketPage.MARKET || args.length != 2) return;
                var categories = plugin.getCategoryManager();
                if (args[1].equals("all")) {
                    cache.remove(PlayerCacheKey.CURRENT_CATEGORY);
                    cache.remove(PlayerCacheKey.SEARCH_QUERY);
                } else {
                    var category = categories.getCategory(args[1]);
                    if (!categories.isEnabled() || category.isEmpty()) {
                        redraw(context, page, number(context.get("zah_selected"), -1));
                        return;
                    }
                    cache.set(PlayerCacheKey.CURRENT_CATEGORY, category.get());
                }
                manager.clearPlayerCache(player, PlayerCacheKey.ITEMS_LISTED, PlayerCacheKey.ITEMS_SEARCH);
                redraw(context, 1, -1);
            }
            case "search" -> {
                if (view != MarketPage.MARKET) return;
                context.close();
                plugin.getChatSearchListener().startDialogSearch(player);
            }
            case "market", "mine", "expired" -> {
                MarketPage target = MarketPage.from(args[0]);
                if (target == view || !dialogs.hasPage(ID, target.tab)) {
                    context.refresh();
                    return;
                }
                context.set("zah_view", target.name());
                context.set("zah_page", Integer.toString(target == MarketPage.MARKET
                        ? cache.get(PlayerCacheKey.CURRENT_PAGE, 1) : 1));
                context.set("zah_selected", null);
                context.page(target.tab);
            }
            case "buy" -> {
                if (view != MarketPage.MARKET) return;
                int id = number(context.get("zah_selected"), -1);
                Item item = currentItem(player, view, id);
                if (item == null || !wasShown(context, id)) {
                    redraw(context, page, -1);
                    return;
                }
                context.close();
                listingActions.openFromDialog(player, item, () -> open(player, view, page));
            }
            case "return" -> {
                if (view == MarketPage.MARKET) return;
                int slot = args.length == 2 ? number(args[1], -1) : -1;
                if (slot < 0 || slot >= PAGE_SIZE) return;
                returnItem(context, view, number(context.get("zah_slot_" + slot), -1));
            }
            default -> { }
        }
    }

    private void returnItem(ClickContext context, MarketPage view, int id) {
        Player player = context.viewer();
        Item item = currentItem(player, view, id);
        if (item == null || !pendingReturns.add(id)) {
            context.refresh();
            return;
        }
        var service = plugin.getAuctionManager().getRemoveService();
        try {
            var claim = view == MarketPage.EXPIRED ? service.removeExpiredItem(player, item, false)
                    : service.removeSellingItem(player, item, false);
            claim.whenComplete((result, error) -> {
                pendingReturns.remove(id);
                if (error != null) plugin.getLogger().log(java.util.logging.Level.WARNING, "Could not return auction item " + id, error);
                plugin.getScheduler().runAtEntity(player, task -> {
                    if (!player.isOnline() || plugin.isShuttingDown()) return;
                    if (result != null && result.itemGiven()) {
                        message(plugin, player, view == MarketPage.EXPIRED ? Message.ITEM_REMOVE_EXPIRED : Message.ITEM_REMOVE_SELLING,
                                "%items%", item.getItemDisplay());
                    } else if (result != null && result.failReason() == RemoveFailReason.INSUFFICIENT_SPACE) {
                        message(plugin, player, Message.NOT_ENOUGH_SPACE);
                    }
                    dialogs.refreshIfOpen(player, ID);
                });
            });
        } catch (RuntimeException | Error failure) {
            pendingReturns.remove(id);
            throw failure;
        }
        context.refresh();
    }

    private boolean canPreviewShulker(Player player) {
        return plugin.getConfiguration().getActions().containerPreview().enable() && dialogs.hasPage(ID, SHULKER_PAGE);
    }

    private boolean openShulker(ClickContext context, int id) {
        Player player = context.viewer();
        if (!canPreviewShulker(player)) return false;
        Item item = currentItem(player, MarketPage.from(context.get("zah_view")), id);
        if (singleShulker(item) == null) return false;
        context.set("zah_selected", Integer.toString(id));
        context.set("zah_shulker_preview", "true");
        if (context.page(SHULKER_PAGE)) return true;
        context.set("zah_shulker_preview", null);
        return false;
    }

    private Item currentItem(Player player, MarketPage view, int id) {
        if (id < 0) return null;
        Item item = plugin.getAuctionManager().getItem(view == MarketPage.EXPIRED ? StorageType.EXPIRED : StorageType.LISTED, id);
        if (item == null || !view.isAvailable(item)) return null;
        return view == MarketPage.MARKET || item.getSellerUniqueId().equals(player.getUniqueId()) ? item : null;
    }

    private static int pageCount(int size) {
        return Math.max(1, (int) ((size + (long) PAGE_SIZE - 1) / PAGE_SIZE));
    }

    private void populateShulker(Player player, Map<String, String> values, Item selected) {
        Inventory[] slots = new Inventory[SHULKER_CONTENTS + 1];
        ItemStack stack = canPreviewShulker(player) ? singleShulker(selected) : null;
        values.put("zah_shulker_available", Boolean.toString(stack != null));
        values.remove("zah_shulker_name");
        boolean empty = true;
        if (stack != null) {
            values.put("zah_shulker_name", dialogs.escape(shortText(itemName(stack), 27)));
            Inventory preview = Bukkit.createInventory(null, 27);
            if (stack.getItemMeta() instanceof BlockStateMeta meta && meta.getBlockState() instanceof ShulkerBox box) {
                ItemStack[] contents = box.getSnapshotInventory().getContents();
                for (int slot = 0; slot < contents.length; slot++) {
                    ItemStack item = contents[slot];
                    if (item == null || item.getType().isAir()) continue;
                    preview.setItem(slot, item.clone());
                    empty = false;
                }
            }
            slots[SHULKER_CONTENTS] = preview;
        }
        values.put("zah_shulker_empty", Boolean.toString(empty));
        views.put(player.getUniqueId(), new View(slots));
    }

    private static ItemStack singleShulker(Item item) {
        if (!(item instanceof AuctionItem auction) || auction.getItemStacks().size() != 1) return null;
        ItemStack stack = auction.getItemStack();
        return ShulkerHelper.isShulkerBox(stack) ? stack : null;
    }

    private static boolean wasShown(ClickContext context, int id) {
        for (int slot = 0; slot < PAGE_SIZE; slot++) {
            if (number(context.get("zah_slot_" + slot), -1) == id) return true;
        }
        return false;
    }

    private static void redraw(ClickContext context, int page, int selectedId) {
        context.set("zah_page", Integer.toString(page));
        context.set("zah_selected", Integer.toString(selectedId));
        context.refresh();
    }

    private boolean canUse(Player player) {
        return !plugin.isShuttingDown() && player.hasPermission(Permission.ZAUCTIONHOUSE_USE.asPermission());
    }

    private static String formatListingPrice(BigDecimal price, NumberFormat compactPrice) {
        if (price.abs().compareTo(THOUSAND) < 0) return price.stripTrailingZeros().toPlainString();
        return compactPrice.format(price).replaceFirst("\\.0(?=[A-Z]$)", "");
    }

    private static String itemName(ItemStack stack) {
        var meta = stack.getItemMeta();
        if (meta != null) {
            var name = meta.hasDisplayName() ? meta.displayName() : meta.itemName();
            if (name != null) return PlainTextComponentSerializer.plainText().serialize(name);
        }
        return stack.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private static String remainingTime(Item item) {
        long expires = item.getExpiredAt().getTime();
        if (expires == 0) return "Never";
        long seconds = Math.max(0, (expires - System.currentTimeMillis() + 999) / 1000);
        if (seconds >= 86_400) return seconds / 86_400 + "d " + seconds / 3600 % 24 + "h";
        if (seconds >= 3600) return seconds / 3600 + "h " + seconds / 60 % 60 + "m";
        if (seconds >= 60) return seconds / 60 + "m " + seconds % 60 + "s";
        return seconds + "s";
    }

    private static String shortText(String text, int limit) {
        String line = text.replaceAll("[\\r\\n]+", " ");
        BreakIterator chars = BreakIterator.getCharacterInstance(Locale.forLanguageTag("th"));
        chars.setText(line);
        int end = chars.first();
        for (int i = 0; i < limit && end != BreakIterator.DONE; i++) {
            end = chars.next();
        }
        return end == BreakIterator.DONE || end == line.length() ? line : line.substring(0, end) + "…";
    }

    private static int number(String value, int fallback) {
        if (value == null) return fallback;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static Inventory display(ItemStack stack) {
        Inventory inventory = Bukkit.createInventory(null, 9);
        inventory.setItem(0, stack);
        return inventory;
    }

    private record View(Inventory[] slots) {}

    private enum MarketPage {
        MARKET("main"),
        MINE("page_3"),
        EXPIRED("page_4");

        private final String tab;

        MarketPage(String tab) {
            this.tab = tab;
        }

        private boolean isAvailable(Item item) {
            return this == EXPIRED ? item.getStatus() == ItemStatus.REMOVED && !item.isExpired() : item.isActivelyListed();
        }

        private static MarketPage from(String value) {
            if ("mine".equalsIgnoreCase(value)) return MINE;
            if ("expired".equalsIgnoreCase(value)) return EXPIRED;
            return MARKET;
        }

        private static MarketPage forPage(String id) {
            if (pageMatches(id, MINE.tab) || pageMatches(id, "my_listings")) return MINE;
            if (pageMatches(id, EXPIRED.tab) || pageMatches(id, "expired_items")) return EXPIRED;
            return MARKET;
        }
    }

    private static boolean pageMatches(String compiledId, String pageId) {
        return compiledId != null && compiledId.endsWith("." + pageId);
    }
}
