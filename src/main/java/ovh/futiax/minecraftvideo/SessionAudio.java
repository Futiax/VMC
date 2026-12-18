package ovh.futiax.minecraftvideo;

// Le son d'une lecture vu par PlaybackSession, quel que soit le moteur (AudioBackend) :
// AudioPlayback (Simple Voice Chat) ou PcmPlayback (paquets de son vanilla, sans mod).
//
// Cycle de vie : cree muet, amorce (isPrimed) pendant le gel de la premiere image, begin() a
// l'instant ou le pacing video demarre, setPaused avec la video, stop() en fin de segment (ou de
// session pour un direct, ou il traverse les tranches : setContinuous + handOff du moteur).
interface SessionAudio {

    // assez de son en tampon pour demarrer sans trou
    boolean isPrimed();

    // la source n'a plus de son (fin, erreur, ou piste absente)
    boolean hasReachedEof();

    // le son devient audible ; idempotent (un direct le rappelle a chaque tranche)
    void begin();

    // jette l'equivalent de n trames de 20 ms en tampon (begin() arrive en retard) ; renvoie
    // le nombre de trames de 20 ms reellement jetees
    int skipFrames(int n);

    // direct : attendre la tranche suivante au lieu de finir sur EOF
    void setContinuous(boolean value);

    void setPaused(boolean value);

    // idempotent ; libere les process et threads
    void stop();
}
