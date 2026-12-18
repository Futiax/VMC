package ovh.futiax.minecraftvideo;

import java.util.List;
import java.util.Locale;

// Moteur du son des videos et des directs (config audio-backend, /vmc sound).
//   pcm : sans mod. Le serveur analyse la bande-son et la rejoue en grains du resource pack par
//         des paquets de son vanilla (PcmPlayback, meme moteur que /mcdata pcm). Mono, son
//         « vocodeur », mais tous les joueurs qui ont le pack l'entendent. Par defaut.
//   svc : Simple Voice Chat (AudioPlayback). Vrai son, mono/stereo/surround, mais le mod doit
//         etre sur le serveur ET chez chaque client.
public enum AudioBackend {
    PCM("pcm"),
    SVC("svc");

    private final String configName;

    AudioBackend(String configName) {
        this.configName = configName;
    }

    public String configName() {
        return configName;
    }

    public static List<String> configNames() {
        return List.of("pcm", "svc");
    }

    // inconnu ou absent -> pcm (le defaut)
    public static AudioBackend fromConfig(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return switch (v) {
            case "svc", "voicechat", "simplevoicechat" -> SVC;
            default -> PCM;
        };
    }
}
