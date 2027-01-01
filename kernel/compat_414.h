#pragma once

#include <errno.h>
#include <stdint.h>
#include <sys/mman.h>
#include <unistd.h>

#ifndef MAP_FIXED_NOREPLACE
#define MAP_FIXED_NOREPLACE 0x100000
#endif

namespace idroid::compat414 {

// Кешируем, поддерживает ли ядро реальный MAP_FIXED_NOREPLACE (Linux 4.17+).
// -1 = ещё не проверяли, 1 = есть, 0 = нет (4.14).
inline int g_has_map_fixed_noreplace = -1;

inline bool range_is_free_hint(void* addr, size_t len) {
    if (!addr || len == 0) return false;
    const uintptr_t start = reinterpret_cast<uintptr_t>(addr);
    if (start > UINTPTR_MAX - len) return false;

    const long page_sz = sysconf(_SC_PAGESIZE);
    if (page_sz <= 0) return false;
    const uintptr_t mask = static_cast<uintptr_t>(page_sz) - 1;
    if ((start & mask) != 0) return false;

    // Пробуем зарезервировать диапазон без MAP_FIXED (ядро использует addr как hint).
    // Если адрес уже занят, ядро вернёт другой адрес — тогда сразу освобождаем его.
    void* probe = ::mmap(addr, len, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (probe == MAP_FAILED) return false;

    if (probe != addr) {
        ::munmap(probe, len);
        errno = EEXIST;
        return false;
    }

    // Диапазон временно зарезервирован нами; вызывающий код должен сразу
    // заменить его целевым mmap(..., MAP_FIXED, ...) (или оставить как есть).
    return true;
}

inline void* mmap_compat(void* addr, size_t len, int prot, int flags, int fd, off_t off) {
    if ((flags & MAP_FIXED_NOREPLACE) == 0) {
        return ::mmap(addr, len, prot, flags, fd, off);
    }

    const int base_flags = flags & ~MAP_FIXED_NOREPLACE;

    if (g_has_map_fixed_noreplace != 0) {
        void* p = ::mmap(addr, len, prot, flags, fd, off);
        if (p != MAP_FAILED) {
            g_has_map_fixed_noreplace = 1;
            return p;
        }
        if (errno == EINVAL || errno == EOPNOTSUPP) {
            // На 4.14 неизвестный флаг может вернуть EINVAL (или EEXIST, если занято).
            // Проверяем, не занят ли адрес реально, прежде чем помечать ядро как без поддержки.
            void* check = ::mmap(addr, 4096, PROT_NONE,
                                 MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
            if (check == MAP_FAILED && errno == EINVAL) {
                g_has_map_fixed_noreplace = 0;
            } else if (check != MAP_FAILED) {
                ::munmap(check, 4096);
                g_has_map_fixed_noreplace = 1;
                errno = EEXIST;
                return MAP_FAILED;
            }
        }
        if (g_has_map_fixed_noreplace == 1) {
            return MAP_FAILED;
        }
    }

    // Путь совместимости для Linux 4.14 (best-effort, без затирания чужих маппингов).
    if (!range_is_free_hint(addr, len)) {
        return MAP_FAILED;
    }

    // Снимаем временный PROT_NONE-резерв и ставим нужный маппинг.
    ::munmap(addr, len);

    void* mapped = ::mmap(addr, len, prot, base_flags | MAP_FIXED, fd, off);
    if (mapped == MAP_FAILED) {
        return MAP_FAILED;
    }
    if (mapped != addr) {
        ::munmap(mapped, len);
        errno = EEXIST;
        return MAP_FAILED;
    }
    return mapped;
}

}  // namespace idroid::compat414
