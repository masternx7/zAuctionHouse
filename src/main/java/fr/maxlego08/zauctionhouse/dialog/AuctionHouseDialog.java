package fr.maxlego08.zauctionhouse.dialog;

import ai.resourcepack.dialogs.api.ClickContext;
import ai.resourcepack.dialogs.api.DialogContainer;
import ai.resourcepack.dialogs.api.DialogEngine;
import ai.resourcepack.dialogs.api.DialogEngineAPI;
import ai.resourcepack.dialogs.api.event.DialogOpenEvent;
import fr.maxlego08.zauctionhouse.ZAuctionPlugin;
import fr.maxlego08.zauctionhouse.api.cache.PlayerCacheKey;
import fr.maxlego08.zauctionhouse.api.inventories.Inventories;
import fr.maxlego08.zauctionhouse.api.item.Item;
import fr.maxlego08.zauctionhouse.api.item.StorageType;
import fr.maxlego08.zauctionhouse.api.utils.Permission;
import fr.maxlego08.zauctionhouse.buttons.list.ListedItemsButton;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.text.BreakIterator;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

public final class AuctionHouseDialog implements Listener {

    public static final String ID = "menu2:ah";
    private static final int PAGE_SIZE = 20;
    private static final Pattern HEX_COLOR = Pattern.compile("[&§]#[0-9a-fA-F]{6}");

    private final ZAuctionPlugin plugin;
    private final DialogEngineAPI dialogs;
    private final ListedItemsButton listingActions;
    private final Map<UUID, View> views = new ConcurrentHashMap<>();

    public AuctionHouseDialog(ZAuctionPlugin plugin) {
        this.plugin = plugin;
        this.dialogs = DialogEngine.api();
        this.listingActions = new ListedItemsButton(plugin, -1);
        for (int slot = 0; slot < PAGE_SIZE; slot++) {
            dialogs.registerContainer(plugin, "zah_market_" + slot, container(slot));
        }
        dialogs.registerContainer(plugin, "zah_preview", container(PAGE_SIZE));
        dialogs.registerAction(plugin, "zauction:ah", this::click);
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    public boolean open(Player player, int page) {
        return dialogs.canOpen(player, ID) && dialogs.open(player, ID, Map.of("zah_page", Integer.toString(page)));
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
        var manager = plugin.getAuctionManager();
        var cache = manager.getCache(player);
        var ids = manager.getItemIdsListedForSale(player);
        int pages = Math.max(1, (int) ((ids.size() + (long) PAGE_SIZE - 1) / PAGE_SIZE));
        int page = Math.clamp(number(values.get("zah_page"), 1), 1, pages);
        int selectedId = number(values.get("zah_selected"), -1);
        var items = manager.resolveItemsForPage(StorageType.LISTED, ids, page - 1, PAGE_SIZE).stream()
                .filter(Item::isActivelyListed).toList();
        Inventory[] slots = new Inventory[PAGE_SIZE + 1];
        Item selected = null;
        ItemStack selectedStack = null;

        for (int slot = 0; slot < PAGE_SIZE; slot++) {
            values.remove("zah_slot_" + slot);
            if (slot >= items.size()) continue;
            Item item = items.get(slot);
            ItemStack stack = item.buildItemStack(player);
            if (stack == null || stack.getType().isAir()) continue;
            slots[slot] = display(stack);
            values.put("zah_slot_" + slot, Integer.toString(item.getId()));
            if (selected == null || item.getId() == selectedId) {
                selected = item;
                selectedStack = stack;
            }
        }

        values.put("zah_page", Integer.toString(page));
        values.put("zah_pages", Integer.toString(pages));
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
            values.put("zah_price", dialogs.escape(plainPrice(selected.getFormattedPrice())));
            values.put("zah_time", remainingTime(selected));
            values.put("zah_buy", selected.getSellerUniqueId().equals(player.getUniqueId()) ? "Remove listing" : "Buy");
        }
        views.put(player.getUniqueId(), new View(slots));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        views.remove(event.getPlayer().getUniqueId());
    }

    private void click(ClickContext context, String argument) {
        Player player = context.viewer();
        if (!ID.equals(context.dialogId()) || !canUse(player)) return;

        var manager = plugin.getAuctionManager();
        var cache = manager.getCache(player);
        int page = number(context.get("zah_page"), 1);
        String[] args = argument.split(" ", 2);
        switch (args[0]) {
            case "previous" -> redraw(context, Math.max(1, page - 1), -1);
            case "next" -> redraw(context, Math.min(number(context.get("zah_pages"), 1), page + 1), -1);
            case "select" -> {
                int slot = args.length == 2 ? number(args[1], -1) : -1;
                if (slot < 0 || slot >= PAGE_SIZE) return;
                int id = number(context.get("zah_slot_" + slot), -1);
                redraw(context, page, id == -1 ? number(context.get("zah_selected"), -1) : id);
            }
            case "sort" -> {
                var config = plugin.getConfiguration().getSort();
                cache.set(PlayerCacheKey.ITEM_SORT, cache.get(PlayerCacheKey.ITEM_SORT, config.defaultSort()).next());
                manager.clearPlayerCache(player, PlayerCacheKey.ITEMS_LISTED, PlayerCacheKey.ITEMS_SEARCH);
                redraw(context, 1, -1);
            }
            case "category" -> {
                if (args.length != 2) return;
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
                context.close();
                plugin.getChatSearchListener().startDialogSearch(player);
            }
            case "mine" -> {
                context.close();
                plugin.getInventoriesLoader().openInventory(player, Inventories.SELLING_ITEMS);
            }
            case "buy" -> {
                int id = number(context.get("zah_selected"), -1);
                Item item = id == -1 ? null : manager.getItem(StorageType.LISTED, id);
                if (item == null || !item.isActivelyListed() || !wasShown(context, id)) {
                    redraw(context, page, -1);
                    return;
                }
                cache.set(PlayerCacheKey.CURRENT_PAGE, page);
                context.close();
                listingActions.openFromDialog(player, item, () -> manager.openMainAuction(player, page));
            }
            default -> { }
        }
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

    private static String itemName(ItemStack stack) {
        var meta = stack.getItemMeta();
        if (meta != null) {
            var name = meta.hasDisplayName() ? meta.displayName() : meta.itemName();
            if (name != null) return PlainTextComponentSerializer.plainText().serialize(name);
        }
        return stack.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private static String plainPrice(String price) {
        return ChatColor.stripColor(ChatColor.translateAlternateColorCodes('&', HEX_COLOR.matcher(price).replaceAll(""))).strip();
    }

    private static String remainingTime(Item item) {
        long expires = item.getExpiredAt().getTime();
        if (expires == 0) return "ไม่หมดอายุ";
        long seconds = Math.max(0, (expires - System.currentTimeMillis() + 999) / 1000);
        if (seconds >= 86_400) return seconds / 86_400 + " วัน " + seconds / 3600 % 24 + " ชม.";
        if (seconds >= 3600) return seconds / 3600 + " ชม. " + seconds / 60 % 60 + " นาที";
        if (seconds >= 60) return seconds / 60 + " นาที " + seconds % 60 + " วิ.";
        return seconds + " วินาที";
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
}
