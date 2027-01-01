// Міст між застосунком і декодером DjVu (djvu.c: https://github.com/kjk/djvudec, коміт 7624a037, ліцензія MIT).
#include <android/bitmap.h>
#include <fcntl.h>
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include "djvu.h"

#define FN(name) Java_io_github_goropai_chytanka_djvu_Djvu_##name

typedef struct { djvu_ctx *ctx; djvu_doc *doc; void *data; size_t size; } Book;
typedef struct { char *p; size_t n, cap; int bad; } Text;

static void put(Text *t, const char *s, size_t n) {
    if (t->bad) return;
    if (t->n + n > t->cap) {
        size_t cap = (t->n + n) * 2 + 1024; char *p = realloc(t->p, cap);
        if (!p) { t->bad = 1; return; }
        t->p = p; t->cap = cap;
    }
    memcpy(t->p + t->n, s, n); t->n += n;
}
// Поля розділено табуляцією, записи - переходом рядка, тож у самому тексті їх бути не може.
static void line(Text *t, const char *head, const char *s) {
    put(t, head, strlen(head));
    for (; s && *s; s++) { char c = (unsigned char)*s < 32 ? ' ' : *s; put(t, &c, 1); }
    put(t, "\n", 1);
}
static jbyteArray bytes(JNIEnv *env, Text *t) {
    jbyteArray a = t->bad || t->n > 0x7fffffff ? NULL : (*env)->NewByteArray(env, (jsize)t->n);
    if (a) (*env)->SetByteArrayRegion(env, a, 0, (jsize)t->n, (const jbyte *)t->p);
    free(t->p); return a;
}

static void shut(Book *b) {
    if (b->doc) djvu_doc_close(b->doc);
    if (b->ctx) djvu_ctx_free(b->ctx);
    if (b->data && b->data != MAP_FAILED) munmap(b->data, b->size);
    free(b);
}

JNIEXPORT jlong JNICALL FN(open)(JNIEnv *env, jclass c, jstring path) {
    const char *p = (*env)->GetStringUTFChars(env, path, NULL); if (!p) return 0;
    int fd = open(p, O_RDONLY | O_CLOEXEC); (*env)->ReleaseStringUTFChars(env, path, p); if (fd < 0) return 0;
    struct stat s; Book *b = calloc(1, sizeof *b);
    if (!b || fstat(fd, &s) || s.st_size < 16) { close(fd); free(b); return 0; }
    b->size = (size_t)s.st_size; b->data = mmap(NULL, b->size, PROT_READ, MAP_PRIVATE, fd, 0); close(fd);
    if (b->data != MAP_FAILED && (b->ctx = djvu_ctx_new(NULL, NULL, NULL, NULL, NULL, NULL))) b->doc = djvu_doc_open(b->ctx, b->data, b->size);
    if (!b->doc) { shut(b); return 0; }
    return (jlong)(intptr_t)b;
}

JNIEXPORT void JNICALL FN(close)(JNIEnv *env, jclass c, jlong h) { shut((Book *)(intptr_t)h); }
JNIEXPORT jint JNICALL FN(count)(JNIEnv *env, jclass c, jlong h) { return djvu_doc_page_count(((Book *)(intptr_t)h)->doc); }

// Ширина й висота готової сторінки (з урахуванням повороту) та роздільність.
JNIEXPORT jintArray JNICALL FN(size)(JNIEnv *env, jclass c, jlong h, jint n) {
    Book *b = (Book *)(intptr_t)h; djvu_render_info r; djvu_page_info i;
    if (djvu_page_render_info(b->doc, n, 1, &r) || djvu_doc_page_info(b->doc, n, &i)) return NULL;
    jintArray a = (*env)->NewIntArray(env, 3); jint v[3] = {r.width, r.height, i.dpi};
    if (a) (*env)->SetIntArrayRegion(env, a, 0, 3, v);
    return a;
}

// Малює сторінку на весь знімок. Декодер зменшує лише в ціле число разів, решту робить білінійна вибірка.
JNIEXPORT jboolean JNICALL FN(draw)(JNIEnv *env, jclass c, jlong h, jint n, jobject bitmap) {
    Book *b = (Book *)(intptr_t)h; AndroidBitmapInfo bi; djvu_render_info r;
    if (AndroidBitmap_getInfo(env, bitmap, &bi) || bi.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || !bi.width || !bi.height || djvu_page_render_info(b->doc, n, 1, &r)) return JNI_FALSE;
    int k = r.width / (int)bi.width; if (k < 1) k = 1;
    djvu_image *m = NULL;
    for (; k >= 1 && !m; k--) m = djvu_page_render(b->doc, n, k);
    if (!m) return JNI_FALSE;
    int w = (int)bi.width, ht = (int)bi.height, parts = m->format == DJVU_FORMAT_GRAY8 ? 1 : 3;
    int *at = malloc(sizeof(int) * 2 * (size_t)w); uint8_t *dst; jboolean ok = JNI_FALSE;
    if (at && !AndroidBitmap_lockPixels(env, bitmap, (void **)&dst)) {
        // Координати - з дробом у 8 бітів; зразок береться в центрі пікселя.
        for (int x = 0; x < w; x++) { int64_t f = ((2 * (int64_t)x + 1) * m->width * 128) / w - 128; if (f < 0) f = 0; if (f > (int64_t)(m->width - 1) * 256) f = (int64_t)(m->width - 1) * 256; at[2 * x] = (int)(f >> 8); at[2 * x + 1] = (int)(f & 255); }
        for (int y = 0; y < ht; y++) {
            int64_t f = ((2 * (int64_t)y + 1) * m->height * 128) / ht - 128; if (f < 0) f = 0; if (f > (int64_t)(m->height - 1) * 256) f = (int64_t)(m->height - 1) * 256;
            int y0 = (int)(f >> 8), fy = (int)(f & 255); const uint8_t *a = m->data + (size_t)y0 * m->stride, *d = y0 + 1 < m->height ? a + m->stride : a; uint8_t *o = dst + (size_t)y * bi.stride;
            for (int x = 0; x < w; x++, o += 4) {
                int i = at[2 * x] * parts, fx = at[2 * x + 1], j = at[2 * x] + 1 < m->width ? i + parts : i;
                for (int p = 0; p < parts; p++) o[p] = (uint8_t)(((a[i + p] * (256 - fx) + a[j + p] * fx) * (256 - fy) + (d[i + p] * (256 - fx) + d[j + p] * fx) * fy + 32768) >> 16);
                if (parts == 1) o[1] = o[2] = o[0];
                o[3] = 255;
            }
        }
        AndroidBitmap_unlockPixels(env, bitmap); ok = JNI_TRUE;
    }
    free(at); djvu_image_destroy(b->ctx, m); return ok;
}

// Кожне слово: «тип ліво верх право низ текст»; перед новим рядком книги - порожній запис.
static void zones(Text *t, const djvu_text_zone *z, int depth) {
    if (z->type <= DJVU_ZONE_LINE) put(t, "\n", 1);
    if (!z->nchildren || z->type >= DJVU_ZONE_WORD || depth > 20) {
        char head[96]; snprintf(head, sizeof head, "%d\t%d\t%d\t%d\t%d\t", z->type, z->x, z->y, z->x + z->w, z->y + z->h);
        if (z->type >= DJVU_ZONE_LINE) { if (z->text) line(t, head, z->text); return; }
        // Без поділу на рядки зберігаємо власні переходи рядка тексту.
        for (const char *s = z->text; s && *s;) { size_t n = strcspn(s, "\n\r\v\f\x1d\x1f"); if (n) { put(t, head, strlen(head)); for (size_t i = 0; i < n; i++) { char c = (unsigned char)s[i] < 32 ? ' ' : s[i]; put(t, &c, 1); } put(t, "\n", 1); } s += n; if (*s) s++; }
        return;
    }
    for (int i = 0; i < z->nchildren; i++) zones(t, &z->children[i], depth + 1);
}

JNIEXPORT jbyteArray JNICALL FN(text)(JNIEnv *env, jclass c, jlong h, jint n) {
    Book *b = (Book *)(intptr_t)h; djvu_page_text_zones *z = djvu_page_text_get_zones(b->doc, n); if (!z) return NULL;
    Text t = {0};
    if (z->root) zones(&t, z->root, 0);
    djvu_text_zones_destroy(b->ctx, z); return bytes(env, &t);
}

static void items(Text *t, const djvu_outline_item *o, int depth) {
    for (int i = 0; i < o->nchildren && depth < 20; i++) {
        char head[48]; snprintf(head, sizeof head, "%d\t%d\t", depth, o->children[i].page_no);
        line(t, head, o->children[i].title); items(t, &o->children[i], depth + 1);
    }
}

JNIEXPORT jbyteArray JNICALL FN(outline)(JNIEnv *env, jclass c, jlong h) {
    Book *b = (Book *)(intptr_t)h; djvu_outline_item *o = djvu_doc_outline(b->doc); if (!o) return NULL;
    Text t = {0}; items(&t, o, 0); djvu_outline_destroy(b->ctx, o); return bytes(env, &t);
}
