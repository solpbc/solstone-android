#!/bin/sh
# Build the maintained apps' launcher icon ladders from the brand app-icon masters.
#
# Usage:  BRAND_DIR=/path/to/brand sh scripts/build-launcher-icons.sh
#
# Each file is rendered straight from its vector at its exact pixel size, never
# downsampled from one larger raster:
#
#   ic_launcher.png             the square fallback icon, from the opaque master
#   ic_launcher_round.png       the same master clipped to a circle
#   ic_launcher_foreground.png  the adaptive foreground layer; the background is
#                               the ic_launcher_background colour, not an image
#   ic_launcher_monochrome.png  phone only: the layer the system tints for themed
#                               icons. Its ring is opaque and its beams are not,
#                               so the two stay distinct in a single tint
#
# The phone and the watch differ in their opaque master: cream for the phone,
# black for Wear OS. They share the adaptive foreground, whose master already
# draws the mark inside the 66dp safe circle of the 108dp canvas, so it is
# rendered at the full canvas with no inset added here.
#
# Only the apps named in the loop at the bottom are rendered. The parked watch
# and glasses sources keep the icons they were tested with.
#
# Output is deterministic: the same brand source and the same librsvg version
# produce byte-identical PNGs, so re-running on an unchanged source leaves the
# tree unchanged.
#
# Requires:
#   rsvg-convert (librsvg)   apt: librsvg2-bin   brew: librsvg

set -eu

# density : legacy px : adaptive canvas px
DENSITIES="mdpi:48:108 hdpi:72:162 xhdpi:96:216 xxhdpi:144:324 xxxhdpi:192:432"

PHONE_MASTER="app-icon/app-icon-cream.svg"
WEAR_MASTER="app-icon/app-icon-watch.svg"
FOREGROUND_MASTER="app-icon/android/ic_launcher_foreground.svg"
MONOCHROME_MASTER="app-icon/android/ic_launcher_monochrome.svg"

if [ -z "${BRAND_DIR:-}" ]; then
    echo "brand: BRAND_DIR is required — point it at your brand asset directory" >&2
    exit 1
fi
if [ ! -d "$BRAND_DIR" ]; then
    echo "brand: BRAND_DIR=$BRAND_DIR not found" >&2
    exit 1
fi
if ! command -v rsvg-convert >/dev/null 2>&1; then
    echo "brand: rsvg-convert (librsvg) not found — apt install librsvg2-bin, or brew install librsvg" >&2
    exit 1
fi
for master in "$PHONE_MASTER" "$WEAR_MASTER" "$FOREGROUND_MASTER" "$MONOCHROME_MASTER"; do
    if [ ! -f "$BRAND_DIR/$master" ]; then
        echo "brand: missing source $BRAND_DIR/$master" >&2
        exit 1
    fi
done

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT INT TERM

# librsvg resolves an <image href> relative to the referring file and refuses to
# climb out of its directory, so the round mask is assembled beside a copy of
# the master rather than pointed at the brand tree.
cat > "$work/round.svg" <<'ROUND'
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 1024">
  <defs><clipPath id="round"><circle cx="512" cy="512" r="512"/></clipPath></defs>
  <g clip-path="url(#round)">
    <image href="square.svg" x="0" y="0" width="1024" height="1024"/>
  </g>
</svg>
ROUND

render() { # px source out
    rsvg-convert -w "$1" -h "$1" "$2" -o "$3"
}

for app in phone wear; do
    res="apps/$app/src/main/res"
    case $app in
        phone) cp "$BRAND_DIR/$PHONE_MASTER" "$work/square.svg" ;;
        wear) cp "$BRAND_DIR/$WEAR_MASTER" "$work/square.svg" ;;
    esac
    for entry in $DENSITIES; do
        density=$(echo "$entry" | cut -d: -f1)
        legacy=$(echo "$entry" | cut -d: -f2)
        canvas=$(echo "$entry" | cut -d: -f3)
        dir="$res/mipmap-$density"
        mkdir -p "$dir"

        render "$legacy" "$work/square.svg" "$dir/ic_launcher.png"
        render "$legacy" "$work/round.svg" "$dir/ic_launcher_round.png"
        render "$canvas" "$BRAND_DIR/$FOREGROUND_MASTER" "$dir/ic_launcher_foreground.png"
        if [ "$app" = phone ]; then
            render "$canvas" "$BRAND_DIR/$MONOCHROME_MASTER" "$dir/ic_launcher_monochrome.png"
        fi
    done
    echo "  launcher: $app  (5 densities)"
done
