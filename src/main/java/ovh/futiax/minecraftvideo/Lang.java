package ovh.futiax.minecraftvideo;

import org.bukkit.configuration.file.FileConfiguration;

// Langue des messages du plugin (config "language", en par defaut, ou fr ; /vmc lang a chaud).
// Les deux textes sont ecrits cote a cote a l'appel : t("français", "English"). Pas de fichier de
// cles a tenir a jour, et le compilateur garantit qu'aucune traduction ne manque.
public final class Lang {

    private static volatile boolean english = true;

    private Lang() {
    }

    public static void load(FileConfiguration config) {
        english = !"fr".equalsIgnoreCase(config.getString("language", "en").trim());
    }

    public static boolean english() {
        return english;
    }

    public static String code() {
        return english ? "en" : "fr";
    }

    public static String t(String fr, String en) {
        return english ? en : fr;
    }
}
