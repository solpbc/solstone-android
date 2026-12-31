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

// Keeps a Garmin watch's glow messages until a glow is whole. Same buffers and freeing as above.
// The request's layout is in src/garmin.rs. The answer is JSON, or empty when the message isn't ours.
int32_t solstone_garmin_glow(
    const uint8_t *data,
    size_t len,
    uint8_t **out_ptr,
    size_t *out_len);

// Makes the end of a Garmin watch's clip playable without its start. Same buffers and freeing as
// above. The answer's layout is in src/garmin.rs.
int32_t solstone_garmin_rest(
    const uint8_t *data,
    size_t len,
    uint8_t **out_ptr,
    size_t *out_len);
