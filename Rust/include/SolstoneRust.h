// SPDX-License-Identifier: AGPL-3.0-only
#pragma once
#include "download.h"
#include "Import.h"
#include "folder.h"
#include <stddef.h>
#include <stdint.h>

// Borrowed input. JSON 1, CSV 2, TSV 3, HTML 4.
// No match 0, transcript 1, unreadable 2, bridge error -1.
int32_t solstone_recognize(int32_t format, const uint8_t *data, size_t len);

// Dispatches one tagged UTF-8 JSON notification request.
// Returns 1 on success with a newly allocated UTF-8 JSON buffer in *out_ptr / *out_len,
// or 0 on argument/internal failure. Free non-NULL *out_ptr with solstone_notice_free.
int32_t solstone_notice_dispatch_json(
    const uint8_t *data,
    size_t len,
    uint8_t **out_ptr,
    size_t *out_len);

void solstone_notice_free(uint8_t *ptr, size_t len);

// Gets a watch's Ogg Opus clip ready for the journal. Same buffers and freeing as above. The
// answer's first byte is 0 sound, 1 no sound, 2 too long, 3 unusable. See src/clip.rs.
// Returning 0 means it couldn't run, and says nothing about the clip.
int32_t solstone_clip_prepare(
    const uint8_t *data,
    size_t len,
    uint8_t **out_ptr,
    size_t *out_len);
