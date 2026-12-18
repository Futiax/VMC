package ovh.futiax.minecraftvideo;

import de.maxhenkel.voicechat.api.BukkitVoicechatService;
import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;

// Enregistre le plugin comme addon Simple Voice Chat et recupere le VoicechatServerApi
// au demarrage du serveur vocal. Branche dans onEnable par register(), appele SEULEMENT si le
// plugin voicechat est la : cette classe implemente une interface de SVC, la charger sans SVC
// leve NoClassDefFoundError. Sans SVC le son passe par le moteur pcm (sans mod).
//
// ATTENTION : VoicechatServerStartedEvent part au demarrage du serveur SVC, donc apres
// l'enable des plugins sur un boot normal. Si on reload le plugin tout seul alors que SVC
// tourne deja l'event peut ne pas repartir -> un vrai restart donne toujours l'api.
public final class VoicechatHook implements VoicechatPlugin {

    public static final String PLUGIN_ID = "minecraftvideo";

    // null si le service SVC n'existe pas (plugin present mais pas encore pret, version cassee...)
    static VoicechatHook register() {
        BukkitVoicechatService service =
                org.bukkit.Bukkit.getServicesManager().load(BukkitVoicechatService.class);
        if (service == null) {
            return null;
        }
        VoicechatHook hook = new VoicechatHook();
        service.registerPlugin(hook);
        return hook;
    }

    private volatile VoicechatServerApi serverApi;

    @Override
    public String getPluginId() {
        return PLUGIN_ID;
    }

    @Override
    public void initialize(VoicechatApi api) {
        // rien ici, l'api serveur arrive par l'event plus bas
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(VoicechatServerStartedEvent.class,
                event -> serverApi = event.getVoicechat());
    }

    public VoicechatServerApi getServerApi() {       // null tant que SVC n'a pas demarre
        return serverApi;
    }

    public boolean isReady() {
        return serverApi != null;
    }
}
