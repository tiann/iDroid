// SPDX-License-Identifier: GPL-3.0-or-later

#include <errno.h>
#include <jni.h>
#include <sys/file.h>

// A Linux flock belongs to an open file description, including copies passed
// through Binder. Never block a provider or the main thread waiting for it.
JNIEXPORT jboolean JNICALL
Java_dev_idroid_panel_DocumentWriter_tryLock(JNIEnv *env, jclass cls, jint fd, jboolean exclusive) {
    (void)env;
    (void)cls;
    int rc;
    do {
        rc = flock(fd, (exclusive ? LOCK_EX : LOCK_SH) | LOCK_NB);
    } while (rc < 0 && errno == EINTR);
    return rc == 0;
}
