package ovh.futiax.minecraftvideo;

import ovh.futiax.minecraftvideo.pcm.PcmAnalyzer;
import ovh.futiax.minecraftvideo.pcm.PcmFeed;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

// Son d'une video ou d'un direct SANS mod (audio-backend: pcm) : la bande-son est analysee par
// PcmFeed (meme moteur que /mcdata pcm) et chaque trame de 50 ms est rejouee en grains du resource
// pack (assets/vmc/sounds/pcm) par des paquets de son vanilla, depuis le main thread, a tous les
// viewers de l'ecran.
//
// HORLOGE. Les ticks du serveur ne sont pas une horloge fiable (un tick en retard, et le son
// trainerait derriere l'image pour toujours). A chaque tick on calcule combien de trames DEVRAIENT
// etre jouees depuis begin() (temps reel, pauses deduites), comme la boucle video ; en retard, les
// trames de trop sont jetees et seule la plus recente est jouee. Un trou de decodage se rattrape
// pareil. En direct, chaque nouvelle tranche repart d'une horloge neuve (comme le flux continu SVC).
//
// POSITION. Le son est pose au centre de l'ecran (le client le place a gauche/droite selon le
// spectateur). Le client attenue lineairement jusqu'a 16 blocs (volume <= 1) : on compense par
// joueur en divisant le volume par l'attenuation a sa distance (borne a 1). Au-dela de
// POSITIONAL_MAX blocs la compensation ne suffit plus, le son est joue sur le joueur lui-meme.
final class PcmPlayback implements SessionAudio {

    private static final long TICK_NANOS = 50_000_000L;
    private static final int PREBUFFER = 4;              // 200 ms
    static final int CAPACITY = 40;                      // 2 s d'avance au plus
    private static final double ATTENUATION = 16;        // distance ou le client rend 0 (volume <= 1)
    private static final double POSITIONAL_MAX = 12;     // gain client 0,25 : compensable jusqu'a x4
    private static final long HANDOFF_WAIT_NANOS = 20_000_000_000L;

    private final Plugin plugin;
    private final Supplier<Collection<Player>> listeners;
    private final World world;
    private final double cx, cy, cz;

    private volatile PcmFeed feed;
    private final BlockingQueue<PcmFeed> handoff = new ArrayBlockingQueue<>(4);
    private volatile boolean continuous;
    private volatile boolean eof;
    private final AtomicBoolean stopped = new AtomicBoolean(false);

    // horloge, gardee par this
    private boolean begun, paused;
    private long beginNanos, pausedTotal, pauseStart;
    private BukkitTask task;
    // main thread seulement
    private long played, drainedSince;

    PcmPlayback(Plugin plugin, PcmFeed feed, World world, double[] center,
                Supplier<Collection<Player>> listeners) {
        this.plugin = plugin;
        this.feed = feed;
        this.world = world;
        this.cx = center[0];
        this.cy = center[1];
        this.cz = center[2];
        this.listeners = listeners;
    }

    @Override
    public boolean isPrimed() {
        PcmFeed f = feed;
        return f.buffered() >= PREBUFFER || f.isFinished();
    }

    @Override
    public boolean hasReachedEof() {
        return eof || (!continuous && feed.isDrained());
    }

    @Override
    public synchronized void begin() {
        if (begun || stopped.get()) {
            return;
        }
        begun = true;
        beginNanos = System.nanoTime();
        pausedTotal = 0;
        if (paused) {
            pauseStart = beginNanos;    // une pause d'avant begin() ne compte pas
        }
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 0L, 1L);
    }

    @Override
    public int skipFrames(int n) {
        int ticks = (int) Math.round(n * 20 / 50.0), dropped = 0;
        PcmFeed f = feed;
        while (dropped < ticks && f.poll() != null) {
            dropped++;
        }
        return dropped * 50 / 20;
    }

    @Override
    public void setContinuous(boolean value) {
        continuous = value;
    }

    // Flux de la tranche suivante d'un direct. false = refuse (arrete ou file pleine) : l'appelant
    // garde le flux et le ferme.
    boolean handOff(PcmFeed next) {
        if (stopped.get()) {
            return false;
        }
        return handoff.offer(next);
    }

    @Override
    public synchronized void setPaused(boolean value) {
        long now = System.nanoTime();
        if (value && !paused) {
            paused = true;
            pauseStart = now;
        } else if (!value && paused) {
            paused = false;
            if (begun) {
                pausedTotal += now - pauseStart;
            }
        }
    }

    @Override
    public void stop() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        synchronized (this) {
            if (task != null) {
                task.cancel();
            }
        }
        feed.close();
        for (PcmFeed pending = handoff.poll(); pending != null; pending = handoff.poll()) {
            pending.close();
        }
    }

    // main thread, chaque tick
    private void tick() {
        if (stopped.get() || eof) {
            return;
        }
        long now = System.nanoTime();
        long due;
        synchronized (this) {
            if (paused) {
                return;
            }
            due = (now - beginNanos - pausedTotal) / TICK_NANOS + 1;
        }
        PcmFeed f = feed;
        if (f.isDrained() && !switchFeed(f, now)) {
            return;
        }
        f = feed;
        List<PcmAnalyzer.Voice> frame = null;
        while (played < due) {
            List<PcmAnalyzer.Voice> next = f.poll();
            if (next == null) {
                break;                  // sous-alimentation : la suite rattrapera l'horloge
            }
            played++;
            frame = next;               // en retard : seule la plus recente est jouee
        }
        if (frame != null && !frame.isEmpty()) {
            play(frame);
        }
    }

    // Flux epuise. En direct, passe a la tranche suivante (horloge neuve) ; sinon, fin du son.
    // Renvoie true si un nouveau flux est en place.
    private boolean switchFeed(PcmFeed done, long now) {
        if (!continuous) {
            eof = true;
            return false;
        }
        PcmFeed next = handoff.poll();
        if (next == null) {
            if (drainedSince == 0) {
                drainedSince = now;
            } else if (now - drainedSince > HANDOFF_WAIT_NANOS) {
                eof = true;
            }
            return false;
        }
        drainedSince = 0;
        done.close();
        feed = next;
        synchronized (this) {
            beginNanos = now;
            pausedTotal = 0;
        }
        played = 0;
        return true;
    }

    private void play(List<PcmAnalyzer.Voice> frame) {
        Location at = new Location(world, cx, cy, cz);
        for (Player p : listeners.get()) {
            if (!p.isOnline()) {
                continue;
            }
            double d = p.getWorld().equals(world) ? p.getEyeLocation().toVector().distance(at.toVector())
                    : Double.MAX_VALUE;
            boolean positional = d <= POSITIONAL_MAX;
            double scale = positional ? 1 / Math.max(0.05, 1 - d / ATTENUATION) : 1;
            for (PcmAnalyzer.Voice v : frame) {
                float vol = (float) Math.min(1.0, v.volume() * scale);
                if (positional) {
                    p.playSound(at, v.sound(), SoundCategory.RECORDS, vol, v.pitch());
                } else {
                    p.playSound(p, v.sound(), SoundCategory.RECORDS, vol, v.pitch());
                }
            }
        }
    }
}
