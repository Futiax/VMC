#version 330
#extension GL_ARB_separate_shader_objects : require

// Ecrit a la main (gen_dct.py n'est pas dans ce depot), MCDATA 1.1.11.
// Passe merge (mur wan) : cible = le canva. Un macrobloc de longueur 0 dans l'en-tete n'a pas de flux
// (mcmm --skip) : on y garde ce qu'on affichait deja (Prev, cible persistante), sinon le pixel
// decode (Img). Mur pas detecte cette frame (Fit) : on garde Prev partout, rien n'est ecrase.

uniform sampler2D ImgSampler;
uniform sampler2D PrevSampler;
uniform sampler2D WordsSampler;   // un mot de 31 bits par texel, octets poids faible d'abord
uniform sampler2D FitSampler;

layout(location = 0) out vec4 fragColor;

const int WW = 512;
const int QB_BITS = 8;
const int ROW_BITS = 21;
const int LEN_BITS = 11;
const int SX = 53;
const int SY = 29;

uint wordAt(int w) {
    ivec4 b = ivec4(round(texelFetch(WordsSampler, ivec2(w % WW, w / WW), 0) * 255.0));
    return (uint(b.r) | (uint(b.g) << 8) | (uint(b.b) << 16) | (uint(b.a) << 24)) & 0x7FFFFFFFu;
}

// k bits (1 a 31) a partir du bit n du flux, poids fort d'abord (bit n = bit 30 - n % 31 du mot n / 31)
uint bitsAt(int n, int k) {
    int w = n / 31;
    int r = 31 - (n - w * 31);
    uint v = wordAt(w) & ((1u << uint(r)) - 1u);
    if (r >= k) return v >> uint(r - k);
    return (v << uint(k - r)) | (wordAt(w + 1) >> uint(31 - k + r));
}

void main() {
    ivec2 f = ivec2(gl_FragCoord.xy);
    vec4 prev = texelFetch(PrevSampler, f, 0);
    bool found = int(round(texelFetch(FitSampler, ivec2(3, 0), 0).a * 255.0)) == 255;
    if (!found) {
        fragColor = prev;
        return;
    }
    // le canva est range ligne 0 = haut (cf passe idct) : macrobloc = pixel / 16
    ivec2 mb = f / 16;
    int len = int(bitsAt(QB_BITS + SY * ROW_BITS + (mb.y * SX + mb.x) * LEN_BITS, LEN_BITS));
    fragColor = len == 0 ? prev : texelFetch(ImgSampler, f, 0);
}
