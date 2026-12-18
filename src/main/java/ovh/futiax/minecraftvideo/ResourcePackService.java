package ovh.futiax.minecraftvideo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

// Pousse le resource pack de VMC (shaders core, post effects, grains du son pcm) aux joueurs qui
// se connectent. MCDATA pousse le sien a cote, avec un autre UUID : le client garde les deux.
//
// Minecraft ne transporte PAS les packs : le serveur envoie une URL + un SHA-1, et c'est le
// CLIENT qui va chercher le zip en HTTP. Le pack est embarque dans le jar (pack.zip, ecrit par
// make-pack.sh).
//
// DEUX modes :
//   - URL (defaut) : l'asset pack.zip de la release GitHub pack-<empreinte>, publiee par la CI
//     (<empreinte> = contenu du pack, pack.id ecrit par make-pack.sh). Rien a ouvrir. Un plugin
//     mis a jour sans toucher au pack garde la meme URL et le meme hash. Pas en dur dans le
//     config.yml : un admin qui met a jour garde son config.yml et resterait sur l'ancien pack.
//   - selfhost : un HttpServer du JDK sur resource-pack-port, et chaque joueur recoit
//     une URL batie sur l'hote qu'IL a utilise pour se connecter (NetworkClient#getVirtualHost).
//   - resource-pack-url : un zip heberge ailleurs, a la place de la release.
public final class ResourcePackService {

    // Les releases du pack, creees par .github/workflows/build.yml, une par contenu.
    private static final String RELEASE_BASE = "https://github.com/Futiax/VMC/releases/download/pack-";
    private static final String ASSET = "/pack.zip";

    private static final int STOP_DELAY_SECONDS = 1;

    private final org.bukkit.plugin.java.JavaPlugin plugin;
    private final boolean enabled;
    private final boolean selfhost;
    private final int port;
    private final String urlOverride;
    private final boolean required;
    private final String prompt;

    private byte[] zip;
    private String contentId;           // empreinte du pack embarque (pack.id), null si absente
    private byte[] bundledSha1;
    private String sha1Hex;
    private String fixedUrl;
    private HttpServer server;
    private final AtomicBoolean hostWarned = new AtomicBoolean();

    private volatile byte[] sendSha1;
    private volatile UUID packId;
    private volatile boolean ready;

    public ResourcePackService(org.bukkit.plugin.java.JavaPlugin plugin) {
        this.plugin = plugin;
        this.enabled = plugin.getConfig().getBoolean("resource-pack", true);
        this.selfhost = plugin.getConfig().getBoolean("resource-pack-selfhost", false);
        this.port = plugin.getConfig().getInt("resource-pack-port", 8099);
        String url = plugin.getConfig().getString("resource-pack-url", "");
        this.urlOverride = url == null ? "" : url.trim();
        this.required = plugin.getConfig().getBoolean("resource-pack-required", false);
        String text = plugin.getConfig().getString("resource-pack-prompt", "");
        this.prompt = text == null || text.isBlank() ? null : text;
    }

    public void enable() {
        if (!enabled || !load()) {
            return;
        }
        if (selfhost) {
            publish(bundledSha1);
            startServer();
            return;
        }
        if (urlOverride.isBlank() && contentId == null) {
            plugin.getLogger().warning(Lang.t("pack.id absent de ce jar : URL du resource pack inconnue.", "pack.id missing from this jar: resource pack URL unknown.")
                    + Lang.t(" Renseigne resource-pack-url, ou rebuild avec ./build.sh.", " Set resource-pack-url, or rebuild with ./build.sh."));
            zip = null;
            return;
        }
        fixedUrl = urlOverride.isBlank() ? RELEASE_BASE + contentId + ASSET : urlOverride;
        plugin.getLogger().info("Resource pack : " + fixedUrl);
        resolveAsync(fixedUrl);
    }

    private void publish(byte[] hash) {
        sendSha1 = hash;
        packId = UUID.nameUUIDFromBytes(hash);
        sha1Hex = HexFormat.of().formatHex(hash);
        ready = true;
    }

    public void disable() {
        if (server != null) {
            server.stop(STOP_DELAY_SECONDS);
            server = null;
        }
        zip = null;
    }

    public void send(Player player) {
        if (zip == null || !ready) {
            return;
        }
        String url = fixedUrl != null ? fixedUrl : selfhostUrl(player);
        if (url == null) {
            if (hostWarned.compareAndSet(false, true)) {
                plugin.getLogger().warning(Lang.t("Impossible de deviner l'adresse a donner aux clients", "Cannot guess the address to give clients")
                        + Lang.t(" pour le resource pack : renseigne resource-pack-url.", " for the resource pack: set resource-pack-url."));
            }
            return;
        }
        player.addResourcePack(packId, url, sendSha1, prompt, required);
    }

    private boolean load() {
        try (InputStream in = plugin.getResource("pack.zip")) {
            if (in == null) {
                plugin.getLogger().info(Lang.t("Aucun resource pack embarque dans ce jar", "No resource pack bundled in this jar")
                        + Lang.t(" (pack/ vide au build) : rien a pousser aux joueurs.", " (pack/ empty at build): nothing to push to players."));
                return false;
            }
            zip = in.readAllBytes();
        } catch (IOException e) {
            plugin.getLogger().warning(Lang.t("Lecture du resource pack embarque ratee : ", "Reading the bundled resource pack failed: ") + e.getMessage());
            return false;
        }
        try (InputStream in = plugin.getResource("pack.id")) {
            contentId = in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            contentId = null;
        }
        try {
            bundledSha1 = MessageDigest.getInstance("SHA-1").digest(zip);
        } catch (NoSuchAlgorithmException e) {
            plugin.getLogger().warning(Lang.t("SHA-1 indisponible sur cette JVM : pack non pousse.", "SHA-1 unavailable on this JVM: pack not pushed."));
            zip = null;
            return false;
        }
        return true;
    }

    private void resolveAsync(String url) {
        Thread thread = new Thread(() -> {
            try {
                HttpClient http = HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .connectTimeout(Duration.ofSeconds(20))
                        .build();
                HttpResponse<byte[]> response = http.send(
                        HttpRequest.newBuilder(URI.create(url))
                                .header("User-Agent", "VMC-plugin")
                                .timeout(Duration.ofMinutes(2))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() != 200) {
                    plugin.getLogger().warning(Lang.t("Le resource pack n'est pas telechargeable (HTTP ", "The resource pack cannot be downloaded (HTTP ")
                            + response.statusCode() + ") : " + url
                            + Lang.t(". Normal si le pack a change et n'est pas encore pousse (la CI", ". Normal if the pack changed and is not pushed yet (CI")
                            + Lang.t(" publie la release pack-<id> au push) : en attendant, teste avec", " publishes the pack-<id> release on push): meanwhile, test with")
                            + Lang.t(" resource-pack-selfhost. On annonce le hash du pack embarque.", " resource-pack-selfhost. Announcing the bundled pack's hash."));
                    fallback();
                    return;
                }
                byte[] remote = MessageDigest.getInstance("SHA-1").digest(response.body());
                publish(remote);
                catchUp();
            } catch (IOException e) {
                plugin.getLogger().info(Lang.t("Resolution du resource pack impossible (", "Could not resolve the resource pack (")
                        + e.getMessage() + Lang.t(") ; on annonce le hash du pack embarque.", "); announcing the bundled pack's hash."));
                fallback();
            } catch (NoSuchAlgorithmException e) {
                // deja signale par load()
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "VMC-pack-resolve");
        thread.setDaemon(true);
        thread.start();
    }

    private void fallback() {
        publish(bundledSha1);
        catchUp();
    }

    private void catchUp() {
        try {
            plugin.getServer().getScheduler().runTask(plugin, () ->
                    plugin.getServer().getOnlinePlayers().forEach(this::send));
        } catch (IllegalStateException | IllegalPluginAccessException e) {
            // plugin en cours de desactivation
        }
    }

    private void startServer() {
        try {
            server = HttpServer.create(new InetSocketAddress(port), 0);
            server.createContext("/", this::serve);
            server.setExecutor(Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "VMC-pack-http");
                thread.setDaemon(true);
                return thread;
            }));
            server.start();
            plugin.getLogger().info(Lang.t("Resource pack servi sur le port ", "Resource pack served on port ") + port
                    + " (sha1 " + sha1Hex + Lang.t("). ATTENTION : ce port n'est pas celui du jeu, il", "). WARNING: this is not the game port, it")
                    + Lang.t(" doit etre joignable par les joueurs.", " must be reachable by players."));
        } catch (IOException e) {
            server = null;
            zip = null;
            plugin.getLogger().warning(Lang.t("Impossible d'ouvrir le port ", "Could not open port ") + port
                    + Lang.t(" pour le resource pack (", " for the resource pack (") + e.getMessage() + Lang.t(") : le pack ne sera pas", "): the pack will not be")
                    + Lang.t(" pousse. Change resource-pack-port, ou repasse en mode URL.", " pushed. Change resource-pack-port, or switch back to URL mode."));
        }
    }

    private String selfhostUrl(Player player) {
        InetSocketAddress virtualHost = player.getVirtualHost();
        String host = virtualHost != null ? virtualHost.getHostString() : null;
        if (host == null || host.isBlank()) {
            host = plugin.getServer().getIp();
        }
        if (host == null || host.isBlank()) {
            return null;
        }
        if (host.indexOf(':') >= 0) {
            host = "[" + host + "]";
        }
        return "http://" + host + ":" + port + "/" + sha1Hex + ".zip";
    }

    private void serve(HttpExchange exchange) throws IOException {
        byte[] body = zip;
        try (exchange) {
            if (body == null || !"GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(body == null ? 404 : 405, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/zip");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }
}
