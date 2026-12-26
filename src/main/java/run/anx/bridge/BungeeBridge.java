package run.anx.bridge;

import net.md_5.bungee.api.CommandSender;
import net.md_5.bungee.api.ProxyServer;
import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.event.PlayerDisconnectEvent;
import net.md_5.bungee.api.event.ProxyPingEvent;
import net.md_5.bungee.api.event.ServerSwitchEvent;
import net.md_5.bungee.api.plugin.Command;
import net.md_5.bungee.api.plugin.Listener;
import net.md_5.bungee.api.plugin.Plugin;
import net.md_5.bungee.event.EventHandler;
import net.md_5.bungee.event.EventPriority;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** BungeeCord and Waterfall adapter. */
public final class BungeeBridge extends Plugin implements Platform, Listener {
    private Agent agent;
    /** What the last measurement has seen behind this proxy. */
    private volatile Map<String, Boolean> backends = Map.of();

    @Override
    public void onEnable() {
        agent = new Agent(this);
        agent.start();
        getProxy().getPluginManager().registerListener(this, this);
        getProxy().getPluginManager().registerCommand(this, new Command("anx", "anx.admin") {
            @Override public void execute(CommandSender sender, String[] args) {
                Commands.run(agent, args, !(sender instanceof ProxiedPlayer), message -> sender.sendMessage(new TextComponent(message)));
            }
        });
        getProxy().getPluginManager().registerCommand(this, new Command("anxlink") {
            @Override public void execute(CommandSender sender, String[] args) {
                if (sender instanceof ProxiedPlayer p) Commands.link(agent, p.getUniqueId(), p.getName(), args, message -> p.sendMessage(new TextComponent(message)));
                else sender.sendMessage(new TextComponent(Commands.playersOnly(agent)));
            }
        });
    }

    @Override public void onDisable() { if (agent != null) agent.stop(); }

    /** Runs last, so the code is kept when another plugin sets the MOTD. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPing(ProxyPingEvent event) {
        if (agent == null || event.getResponse() == null) return;
        String suffix = agent.motdSuffix();
        if (suffix.isEmpty()) return;
        BaseComponent description = event.getResponse().getDescriptionComponent();
        event.getResponse().setDescriptionComponent(new TextComponent(
                description == null ? new TextComponent("") : description, new TextComponent(suffix)));
    }

    /** The first server of a player is a join, every next one a move inside the network. */
    @EventHandler
    public void onServer(ServerSwitchEvent event) {
        if (agent == null) return;
        ProxiedPlayer p = event.getPlayer();
        if (event.getFrom() == null) agent.joined(person(p)); else if (p.getServer() != null) agent.moved(p.getUniqueId(), p.getServer().getInfo().getName());
    }

    @EventHandler
    public void onLeave(PlayerDisconnectEvent event) { if (agent != null) agent.left(event.getPlayer().getUniqueId(), false); }

    private static Person person(ProxiedPlayer p) {
        Skin skin = skin(p);
        return new Person(p.getUniqueId(), p.getName(), p.getServer() == null ? null : p.getServer().getInfo().getName(), 0, false, -1, skin == null ? null : skin.url(), skin != null && skin.slim());
    }

    /** The profile of a login is not a part of the BungeeCord API; without it there is simply no skin. */
    private static Skin skin(ProxiedPlayer p) {
        try {
            Object profile = p.getPendingConnection().getClass().getMethod("getLoginProfile").invoke(p.getPendingConnection());
            Object[] list = profile == null ? null : (Object[]) profile.getClass().getMethod("getProperties").invoke(profile);
            if (list != null) for (Object x : list) if ("textures".equals(x.getClass().getMethod("getName").invoke(x))) return Platform.skinOf(String.valueOf(x.getClass().getMethod("getValue").invoke(x)));
        } catch (ReflectiveOperationException | RuntimeException ignored) { /* another fork */ }
        return null;
    }

    @Override public Set<String> abilities() { return Set.of("players", "switches", "skins", "link"); }

    @Override
    public CompletableFuture<Collection<Person>> people() {
        List<Person> all = new ArrayList<>();
        for (ProxiedPlayer p : getProxy().getPlayers()) all.add(person(p));
        return CompletableFuture.completedFuture(all);
    }

    @Override
    public CompletableFuture<Game> game(boolean detailed) {
        long ping = 0; int n = 0;
        for (ProxiedPlayer p : getProxy().getPlayers()) { n++; ping += Math.max(0, p.getPing()); }
        Map<String, Boolean> b = backends;
        int limit = getProxy().getConfig().getPlayerLimit();
        return CompletableFuture.completedFuture(new Game(n, limit > 0 ? limit : null, null, null, null, null, n == 0 ? null : (int) (ping / n), null, null, b.isEmpty() ? null : b.size(), b.isEmpty() ? null : (int) b.values().stream().filter(x -> x).count(), List.of()));
    }

    @Override
    public List<Extension> extensions() {
        List<Extension> all = new ArrayList<>();
        for (Plugin p : getProxy().getPluginManager().getPlugins()) all.add(new Extension(false, p.getDescription().getName(), p.getDescription().getVersion(), true));
        return all;
    }

    @Override public String id() { return "bungeecord"; }
    @Override public String software() { return getProxy().getName(); }
    @Override public String softwareVersion() { return getProxy().getVersion(); }
    @Override public Path dataDir() { return getDataFolder().toPath(); }
    @Override public void info(String message) { getLogger().info(message); }
    @Override public void warn(String message) { getLogger().warning(message); }
    @Override public void dispatchConsole(String command) {
        ProxyServer.getInstance().getPluginManager().dispatchCommand(getProxy().getConsole(), command);
    }

    @Override
    public CompletableFuture<Stats> stats() {
        List<UUID> ids = new ArrayList<>();
        for (ProxiedPlayer player : getProxy().getPlayers()) ids.add(player.getUniqueId());
        Map<String, Integer> players = new LinkedHashMap<>();
        Map<String, Boolean> backendUp = new ConcurrentHashMap<>();
        List<CompletableFuture<?>> pings = new ArrayList<>();
        for (ServerInfo server : getProxy().getServers().values()) {
            players.put(server.getName(), server.getPlayers().size());
            CompletableFuture<Boolean> pingFuture = new CompletableFuture<>();
            server.ping((ping, error) -> pingFuture.complete(error == null && ping != null));
            pings.add(pingFuture.completeOnTimeout(false, 3, TimeUnit.SECONDS)
                    .thenAccept(up -> backendUp.put(server.getName(), up)));
        }
        Integer maximum = getProxy().getConfig().getPlayerLimit() > 0 ? getProxy().getConfig().getPlayerLimit() : null;
        return CompletableFuture.allOf(pings.toArray(CompletableFuture[]::new)).handle((ignored, error) -> {
            backends = Map.copyOf(backendUp);
            return new Stats(getProxy().getOnlineCount(), maximum, ids, players, backends, List.of(software() + " " + softwareVersion()));
        });
    }
}
