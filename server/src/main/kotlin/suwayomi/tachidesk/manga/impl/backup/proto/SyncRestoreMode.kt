package suwayomi.tachidesk.manga.impl.backup.proto

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

/** SyncYomi merges by `version` only, so a sync restore has to adopt the server's version with its content. */
enum class SyncRestoreMode {
    /** Backup file: merge content (read || read, max progress), copy versions. */
    NONE,

    /** Sync response: overwrite rows whose remote version >= local and adopt it; keep newer local rows. */
    ADOPT,

    /**
     * One-time convergence after M0063: merge like a file restore. A manga in the library here and a chapter
     * with reading data here get `max(local, remote) + 1` so the merged copy wins the next upload (chapter
     * versions used to be stuck at 0); anything else takes the server's version.
     */
    CONVERGE,
    ;

    val isSync: Boolean
        get() = this != NONE
}

/** What a sync restore does with the tracker entries of a manga whose server copy wins. */
enum class SyncTracking {
    /** Take the server's entries and keep the ones held only here. */
    RECEIVE,

    /** As [RECEIVE], and raise a manga left with an entry the server lacks so that its next upload carries it. */
    BASELINE,

    /** The server's list replaces the supported trackers held here, which is only right when no client can have emptied it by saying nothing. */
    MIRROR,
}
