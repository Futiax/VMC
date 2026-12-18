package ovh.futiax.minecraftvideo;


import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Le demon C (mcmm --daemon, natives/vmc_daemon.h) ecrit ses messages de chat en francais. Plutot
// que de recompiler le binaire natif, on les traduit ici a la reception (OP_CHAT) quand la langue
// est l'anglais. Chaque motif reprend un format de dm_chat/dm_chatf ; (.+?) capture les valeurs.
// Un message inconnu (binaire plus recent) passe tel quel.
final class DaemonText {

    private DaemonText() {
    }

    private record Rule(Pattern fr, String en) {}

    private static Rule r(String regex, String en) {
        return new Rule(Pattern.compile(regex), en);
    }

    private static final String P = "\\[MinecraftVideo\\] ";

    private static final List<Rule> RULES = List.of(
            r(P + "Seul un joueur peut lancer une vidéo sans position \\(ajoute : at <x> <y> <z> \\[yaw\\]\\)\\.",
                    "[MinecraftVideo] Only a player can start a video without a position (add: at <x> <y> <z> [yaw])."),
            r("Utilisation : /video play <url-ou-chemin> \\[l\\] \\[h\\] \\[fps\\] \\[at <x> <y> <z> \\[yaw\\]\\]",
                    "Usage: /video play <url-or-path> [w] [h] [fps] [at <x> <y> <z> [yaw]]"),
            r(P + "La taille de l'écran doit être entre 1x1 et (\\d+)x(\\d+) cartes\\.",
                    "[MinecraftVideo] The screen size must be between 1x1 and $1x$2 maps."),
            r(P + "Les fps doivent être entre 1 et (\\d+)\\.", "[MinecraftVideo] fps must be between 1 and $1."),
            r(P + "Erreur interne : disposition du mur data invalide\\.", "[MinecraftVideo] Internal error: invalid data wall layout."),
            r(P + "Mémoire insuffisante dans le daemon C\\.", "[MinecraftVideo] Out of memory in the C daemon."),
            r(P + "Impossible de démarrer ffmpeg\\.", "[MinecraftVideo] Cannot start ffmpeg."),
            r(P + "\\[Daemon C\\] Lancement de (.+) sur un écran de (\\d+)x(\\d+) cartes à (\\d+) fps \\((\\w+)\\)\\.\\.\\.",
                    "[MinecraftVideo] [C daemon] Starting $1 on a $2x$3 map screen at $4 fps ($5)..."),
            r(P + "Aucune vidéo en cours\\.", "[MinecraftVideo] No video playing."),
            r(P + "Vidéo arrêtée\\.", "[MinecraftVideo] Video stopped."),
            r(P + "Déjà en pause\\.", "[MinecraftVideo] Already paused."),
            r(P + "En pause\\.", "[MinecraftVideo] Paused."),
            r(P + "La vidéo n'est pas en pause\\.", "[MinecraftVideo] The video is not paused."),
            r(P + "Lecture reprise\\.", "[MinecraftVideo] Playback resumed."),
            r("Utilisation : /video seek <\\+s\\|-s\\|\\[hh:\\]mm:ss>", "Usage: /video seek <+s|-s|[hh:]mm:ss>"),
            r("Temps invalide\\. Exemples : (.*)", "Invalid time. Examples: $1"),
            r(P + "Déplacement impossible\\.", "[MinecraftVideo] Seek failed."),
            r(P + "Déplacement à (.+)\\.\\.\\.", "[MinecraftVideo] Seeking to $1..."),
            r(P + "\\[Daemon C\\] Source : (.*)", "[MinecraftVideo] [C daemon] Source: $1"),
            r("  Écran : (\\d+)x(\\d+) cartes @ (\\d+) fps \\((\\w+)\\) \\| Spectateurs : (\\d+)",
                    "  Screen: $1x$2 maps @ $3 fps ($4) | Viewers: $5"),
            r("  Position : (.+) \\| Images : (\\d+) \\| Conv\\. : ([\\d.]+) ms/image \\| Perdues : (\\d+)",
                    "  Position: $1 | Frames: $2 | Conv.: $3 ms/frame | Lost: $4"),
            r(P + "\\[Daemon C\\] Réglages : (\\d+)x(\\d+) cartes @ (\\d+) fps, rendu (\\w+) \\(mur (.+)\\)",
                    "[MinecraftVideo] [C daemon] Settings: $1x$2 maps @ $3 fps, render $4 (wall $5)"),
            r(P + "Taille par défaut : (\\d+)x(\\d+) cartes\\.", "[MinecraftVideo] Default size: $1x$2 maps."),
            r(P + "La taille doit être entre 1x1 et (\\d+)x(\\d+)\\.", "[MinecraftVideo] The size must be between 1x1 and $1x$2."),
            r(P + "Taille d'écran par défaut réglée à (\\d+)x(\\d+) cartes\\.",
                    "[MinecraftVideo] Default screen size set to $1x$2 maps."),
            r(P + "Fps par défaut : (\\d+)\\.", "[MinecraftVideo] Default fps: $1."),
            r(P + "Images par seconde par défaut réglées à (\\d+) fps\\.", "[MinecraftVideo] Default frames per second set to $1 fps."),
            r(P + "Mode de rendu : (\\w+)\\.", "[MinecraftVideo] Render mode: $1."),
            r(P + "Le mode de rendu doit être normal, dither, strict ou data\\.",
                    "[MinecraftVideo] The render mode must be normal, dither, strict or data."),
            r(P + "Mode de rendu réglé sur (\\w+)\\.", "[MinecraftVideo] Render mode set to $1."),
            r(P + "Mur data : (.+)\\.", "[MinecraftVideo] Data wall: $1."),
            r(P + "Le mur data doit être wan ou lan\\.", "[MinecraftVideo] The data wall must be wan or lan."),
            r(P + "Mur data réglé sur (.+)\\.", "[MinecraftVideo] Data wall set to $1."),
            r(P + "Patchs partiels des cartes : (\\w+)\\.", "[MinecraftVideo] Partial map patches: $1."),
            r(P + "qmin data : (\\d+)\\.", "[MinecraftVideo] Data qmin: $1."),
            r(P + "qmin doit être entre 0 et 255\\.", "[MinecraftVideo] qmin must be between 0 and 255."),
            r(P + "qmin data réglé à (\\d+)\\.", "[MinecraftVideo] Data qmin set to $1."),
            r(P + "Saut data : off\\.", "[MinecraftVideo] Data skip: off."),
            r(P + "Saut data : (\\d+)%, rafraîchissement toutes les (\\d+) images\\.",
                    "[MinecraftVideo] Data skip: $1%, refresh every $2 frames."),
            r(P + "skip doit être off ou entre 0 et 10000\\.", "[MinecraftVideo] skip must be off or between 0 and 10000."),
            r(P + "Saut data désactivé\\.", "[MinecraftVideo] Data skip off."),
            r(P + "Saut data réglé à (\\d+)%, rafraîchissement toutes les (\\d+) images\\.",
                    "[MinecraftVideo] Data skip set to $1%, refresh every $2 frames."),
            r(P + "Sous-commande /vmc inconnue\\.", "[MinecraftVideo] Unknown /vmc subcommand."));

    static String translate(String msg) {
        if (!Lang.english()) {
            return msg;
        }
        // "/video status" ajoute ce marqueur apres la source
        boolean paused = msg.endsWith(" [EN PAUSE]");
        String body = paused ? msg.substring(0, msg.length() - " [EN PAUSE]".length()) : msg;
        for (Rule rule : RULES) {
            Matcher m = rule.fr().matcher(body);
            if (m.matches()) {
                String out = m.replaceFirst(rule.en());
                return paused ? out + " [PAUSED]" : out;
            }
        }
        return msg;
    }
}
