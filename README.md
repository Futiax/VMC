# VMC

Vidéos, photos et directs sur des **écrans de cartes virtuels** dans Minecraft (Paper 26.3+),
avec le son. Tout passe par des paquets : faux ids d'entités et de cartes, rien n'est écrit dans le
monde (le seul fichier écrit est le cache des sources distantes).

- Images : le binaire natif `mcmm` (C, embarqué dans le jar) décode avec ffmpeg et convertit
  chaque image en couleurs de carte ; le plugin envoie les cartes qui ont changé.
- Son : par défaut **sans mod** (`audio-backend: pcm`). Une FFT côté serveur choisit à chaque tick
  des grains du resource pack (16 sinusoïdes, 6 bandes de bruit), rejoués par des paquets de son
  vanilla au centre de l'écran. Le son est mono, de qualité « vocodeur ». Pour un vrai son stéréo ou
  surround, utilise [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat) (serveur +
  clients) et tape `/vmc sound svc`.
- Rendus : `normal`, `dither`, `strict` (un pixel source = un pixel de carte) et `data`. Le rendu
  `data` envoie un mur de données qu'un post-effect du pack décode en image plein écran (JPEG de
  base, murs WAN 4×2 ou LAN 5×3).

Le plugin [MCDATA](https://github.com/Futiax/MCDATA) (canal de données par les cartes, POCs, DOOM)
est séparé. S'il est installé à côté, il s'appuie sur VMC pour `/mcdata video` et `/mcdata pcm`.
Chaque plugin pousse son propre resource pack, et le client garde les deux. Les deux packs
contiennent le **même** `core/text.vsh` et `core/text.fsh`, qu'il faut garder identiques.

## Prérequis

- **Serveur** : Paper 26.3 (ou compatible) et Java 21+
- Le plugin [**PacketEvents**](https://modrinth.com/plugin/packetevents) (>= 2.13.0)
- ffmpeg et yt-dlp : pris dans le PATH, sinon téléchargés au premier démarrage dans `plugins/VMC/bin`
- Optionnel : Simple Voice Chat, pour `/vmc sound svc`
- Les joueurs doivent accepter le resource pack. Par défaut il est téléchargé depuis sa release
  GitHub `pack-<id>` ; avec `resource-pack-selfhost: true`, le plugin le sert lui-même sur le port 8099.

## Commandes (permission `minecraftvideo.use`)

```
/video play <url|fichier> [l] [h] [fps] [at <x> <y> <z> [yaw]]   : lire une vidéo (YouTube et 1000+ sites via yt-dlp)
/video queue add|list|remove <n>|clear, /video skip              : file d'attente
/video seek <+s|-s|[hh:]mm:ss>, pause, resume, stop, status      : contrôle de la lecture
/video subs list|<n>|off                                         : sous-titres texte de la source
/video watch [on|off] [joueur]                                   : caméra fixée face à l'écran
/photo <url|fichier> [l] [h], /photo stop                        : image fixe
/stream <url>, delay <s>, stop, status                           : direct (Twitch, YouTube live, HLS)
/seat [all|joueur], /seat off                                    : spectateurs assis devant l'écran
/slots [n], /slots private add|remove <joueur>                   : limite de joueurs à chaud, places réservées
/vmc                                                             : réglages (size, fps, sound, audio, avsync, render, data, sub, debug...)
/vmc sound <pcm|svc>                                             : moteur du son
/vmc explain                                                     : schéma des commandes ; un clic montre les flux, puis le code
/vmc lang <en|fr>                                                : langue des messages
```

## Compilation

```bash
./build.sh        # augmente la version, construit pack.zip, compile avec Maven
make server       # copie le jar dans server/plugins/
make natives      # recompile mcmm depuis src/main/resources/natives/mcmm.c
tools/pcm/sim.sh <source>   # simulateur hors jeu du son pcm (sim.wav / ref.wav)
python3 tools/pcm/gen_grains.py --install   # régénère les grains du son pcm dans le pack
```

MCDATA se compile contre ce dépôt : son `./build.sh` fait un `mvn install` de VMC, et sa CI fait de
même avec la branche `main`.

Sous licence GPL v3.
