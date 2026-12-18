#include "pkg_crypto.h"

#include <pthread.h>
#include <stdatomic.h>

/*
 * Pool persistente com balanceamento dinâmico (work-stealing sem bloqueios): cada rodada publica
 * um cursor atômico em blocos e os workers puxam micro-lotes (32–256 KiB) conforme ficam livres.
 * Em SoCs assimétricos (big.LITTLE), núcleos rápidos absorvem mais lotes sem esperar os lentos.
 * Chamadas concorrentes recorrem a threads temporárias mantendo reentrância total.
 *
 * Invariantes auditados (ausência de deadlock/race):
 * - pool_lock nunca é mantido durante drain_round(): uma transformação que chame o particionador de
 *   novo (aninhado) encontra pool_busy e usa threads temporárias, sem autobloqueio.
 * - Toda leitura/escrita de pool_round, pool_active, has_work, pool_busy e pool_stop ocorre sob
 *   pool_lock; as esperas usam laços `while` (tolerantes a despertares espúrios).
 * - Os dados escritos pelos workers ficam visíveis ao chamador pelo par unlock/lock de pool_lock
 *   (pool) ou por pthread_join (temporárias): relação happens-before completa.
 * - num_threads <= 1 (ou volume pequeno) executa inline na thread chamadora, sem tocar no pool.
 * - Falha ao criar threads degrada para menos workers (no limite, a própria chamadora faz tudo).
 */

enum {
    MIN_PARALLEL_BYTES = 128 * 1024,
    TARGET_CHUNK_FLOOR = 2048,  /* 32 KiB */
    MAX_CHUNK_BLOCKS = 16384,   /* 256 KiB */
    MIN_PARALLEL_SECTORS = 64,  /* 128 KiB */
    TARGET_SECTOR_FLOOR = 16,   /* 32 KiB */
    MAX_CHUNK_SECTORS = 128,    /* 256 KiB */
    MAX_TASKS = 16,
    MAX_WORKERS = MAX_TASKS - 1,
};

struct dynamic_round {
    pkg_block_transform transform;
    pkg_sector_transform sector_transform;
    const void *context;
    uint8_t *data;
    size_t total_length;
    size_t total_units;
    size_t chunk_units;
    size_t unit_bytes;
    _Atomic size_t next_unit;
};

struct worker_slot {
    pthread_t thread;
    pthread_cond_t wake;
    unsigned id;
    bool has_work;
};

static pthread_mutex_t pool_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t pool_done = PTHREAD_COND_INITIALIZER;
static struct worker_slot pool_slots[MAX_WORKERS];
static unsigned pool_workers;
static bool pool_busy;
static bool pool_stop;
static unsigned pool_active;
static struct dynamic_round *pool_round;

static void drain_round(struct dynamic_round *round)
{
    const pkg_block_transform transform = round->transform;
    const pkg_sector_transform sector_transform = round->sector_transform;
    const void *context = round->context;
    uint8_t *const data = round->data;
    const size_t total_length = round->total_length;
    const size_t total_units = round->total_units;
    const size_t chunk = round->chunk_units;
    const size_t unit_bytes = round->unit_bytes;
    const size_t chunk_bytes = chunk * unit_bytes;
    for (;;) {
        const size_t start = atomic_fetch_add_explicit(&round->next_unit, chunk, memory_order_relaxed);
        if (start >= total_units) {
            break;
        }
        const size_t offset = start * unit_bytes;
        const size_t remaining = total_length - offset;
        const size_t len = remaining < chunk_bytes ? remaining : chunk_bytes;
        if (sector_transform != NULL) {
            sector_transform(context, start, data + offset, len / 2048);
        } else {
            transform(context, start, data + offset, len);
        }
    }
}

static void *pool_worker(void *argument)
{
    struct worker_slot *const slot = argument;
    pthread_mutex_lock(&pool_lock);
    for (;;) {
        while (!pool_stop && !slot->has_work) {
            pthread_cond_wait(&slot->wake, &pool_lock);
        }
        if (pool_stop) {
            break;
        }
        slot->has_work = false;
        struct dynamic_round *const round = pool_round;
        pthread_mutex_unlock(&pool_lock);
        if (round != NULL) {
            drain_round(round);
        }
        pthread_mutex_lock(&pool_lock);
        if (--pool_active == 0) {
            pthread_cond_signal(&pool_done);
        }
    }
    pthread_mutex_unlock(&pool_lock);
    return NULL;
}

static void *run_temp_worker(void *argument)
{
    drain_round(argument);
    return NULL;
}

/* Fallback reentrante quando o pool já está em uso por outra thread chamadora. */
static void run_with_temporary_threads(struct dynamic_round *round, unsigned count)
{
    pthread_t threads[MAX_TASKS - 1];
    bool started[MAX_TASKS - 1] = {false};
    if (count > MAX_TASKS) {
        count = MAX_TASKS;
    }
    for (unsigned i = 0; i + 1 < count; ++i) {
        started[i] = pthread_create(&threads[i], NULL, run_temp_worker, round) == 0;
    }
    drain_round(round);
    for (unsigned i = 0; i + 1 < count; ++i) {
        if (started[i]) {
            pthread_join(threads[i], NULL);
        }
    }
}

static void run_with_pool(struct dynamic_round *round, unsigned count)
{
    if (count > MAX_TASKS) {
        count = MAX_TASKS;
    }
    const unsigned want_workers = count - 1;
    pthread_mutex_lock(&pool_lock);
    if (pool_busy || pool_stop) {
        pthread_mutex_unlock(&pool_lock);
        run_with_temporary_threads(round, count);
        return;
    }
    pool_busy = true;
    while (pool_workers < want_workers && pool_workers < MAX_WORKERS) {
        const unsigned id = pool_workers;
        pool_slots[id].id = id;
        pool_slots[id].has_work = false;
        if (pthread_cond_init(&pool_slots[id].wake, NULL) != 0) {
            break;
        }
        if (pthread_create(&pool_slots[id].thread, NULL, pool_worker, &pool_slots[id]) != 0) {
            pthread_cond_destroy(&pool_slots[id].wake);
            break;
        }
        ++pool_workers;
    }
    const unsigned active_workers = pool_workers < want_workers ? pool_workers : want_workers;
    pool_active = active_workers + 1;
    pool_round = round;
    for (unsigned i = 0; i < active_workers; ++i) {
        pool_slots[i].has_work = true;
        pthread_cond_signal(&pool_slots[i].wake);
    }
    pthread_mutex_unlock(&pool_lock);

    drain_round(round);

    pthread_mutex_lock(&pool_lock);
    --pool_active;
    while (pool_active != 0) {
        pthread_cond_wait(&pool_done, &pool_lock);
    }
    pool_round = NULL;
    pool_busy = false;
    pthread_mutex_unlock(&pool_lock);
}

static size_t choose_chunk_units(size_t total_units, unsigned num_threads, size_t floor_units, size_t max_units)
{
    size_t chunk = total_units / ((size_t)num_threads * 4);
    if (chunk < floor_units) {
        chunk = total_units / num_threads;
    }
    if (chunk < 1) {
        chunk = 1;
    }
    if (chunk > max_units) {
        chunk = max_units;
    }
    return chunk;
}

void pkg_transform_blocks(pkg_block_transform transform, const void *context,
                          uint8_t *data, size_t length, unsigned num_threads)
{
    if (length == 0) {
        return;
    }
    if (num_threads > MAX_TASKS) {
        num_threads = MAX_TASKS;
    }
    /* Arredonda para cima sem `length + 15`, que transbordaria perto de SIZE_MAX (size_t de 32 bits). */
    const size_t total_blocks = length / 16 + (length % 16 != 0);
    if (length < MIN_PARALLEL_BYTES || num_threads < 2 || total_blocks < num_threads) {
        transform(context, 0, data, length);
        return;
    }

    struct dynamic_round round = {
        .transform = transform,
        .sector_transform = NULL,
        .context = context,
        .data = data,
        .total_length = length,
        .total_units = total_blocks,
        .chunk_units = choose_chunk_units(total_blocks, num_threads, TARGET_CHUNK_FLOOR, MAX_CHUNK_BLOCKS),
        .unit_bytes = 16,
    };
    atomic_init(&round.next_unit, 0);
    run_with_pool(&round, num_threads);
}

void pkg_transform_sectors(pkg_sector_transform transform, const void *context,
                           uint8_t *data, size_t sector_count, unsigned num_threads)
{
    if (sector_count == 0) {
        return;
    }
    if (num_threads > MAX_TASKS) {
        num_threads = MAX_TASKS;
    }
    if (sector_count < MIN_PARALLEL_SECTORS || num_threads < 2) {
        transform(context, 0, data, sector_count);
        return;
    }

    struct dynamic_round round = {
        .transform = NULL,
        .sector_transform = transform,
        .context = context,
        .data = data,
        .total_length = sector_count * 2048,
        .total_units = sector_count,
        .chunk_units = choose_chunk_units(sector_count, num_threads, TARGET_SECTOR_FLOOR, MAX_CHUNK_SECTORS),
        .unit_bytes = 2048,
    };
    atomic_init(&round.next_unit, 0);
    run_with_pool(&round, num_threads);
}

void pkg_thread_pool_shutdown(void)
{
    pthread_mutex_lock(&pool_lock);
    /* pool_stop já ativo = outro shutdown em andamento: sem isso, a segunda chamada reativaria o pool
     * (pool_stop = false) enquanto a primeira ainda faz join/cond_destroy dos mesmos slots. */
    if (pool_busy || pool_stop) {
        pthread_mutex_unlock(&pool_lock);
        return;
    }
    pool_stop = true;
    const unsigned workers = pool_workers;
    pool_workers = 0;
    for (unsigned i = 0; i < workers; ++i) {
        pthread_cond_signal(&pool_slots[i].wake);
    }
    pthread_mutex_unlock(&pool_lock);
    for (unsigned i = 0; i < workers; ++i) {
        pthread_join(pool_slots[i].thread, NULL);
        pthread_cond_destroy(&pool_slots[i].wake);
        pool_slots[i].has_work = false;
    }
    pthread_mutex_lock(&pool_lock);
    pool_stop = false;
    pthread_mutex_unlock(&pool_lock);
}
