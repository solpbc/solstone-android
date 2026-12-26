// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Keeps the owner's place in the page while its width changes and comes back. A wider page is shorter, so
 * turning the device or tucking Home away can end above where they were. When the width returns and nothing
 * was scrolled in between, so does the place. The same goes for the page's own lock, which takes its content
 * away until it has checked. The app is told nothing of it.
 */
internal fun keepPagePlace(view: WebView, url: String) {
    val origin = journalOriginOf(url) ?: return
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    runCatching { WebViewCompat.addDocumentStartJavaScript(view, PAGE_PLACE_SCRIPT, setOf(origin)) }
}

private const val PAGE_PLACE_SCRIPT = """
(() => {
  if (window !== window.top) return;
  const COVER = 'data-dashboard-covered';
  // How long after its width changed a page can still be moved by that.
  const SETTLE_MS = 600;
  const width = () => document.documentElement?.clientWidth ?? 0;
  const covered = () => document.documentElement?.hasAttribute(COVER) === true;
  // The last place scrolled to: at what width, on which page, and where everything that scrolls stood.
  let kept = null;
  let last = 0;
  let settledAt = 0;
  let touched = false;

  const putBack = async () => {
    touched = false;
    settledAt = performance.now() + SETTLE_MS;
    const place = kept;
    if (place?.width !== last) return;
    const there = new Set();
    while (!touched && kept === place && width() === place.width && !covered() &&
        place.page === location.href && performance.now() < settledAt) {
      for (const [element, top] of place.tops) {
        if (!element.isConnected) continue;
        if (Math.abs(element.scrollTop - top) <= 1) {
          there.add(element);
        } else if (there.has(element) && top <= element.scrollHeight - element.clientHeight) {
          // It was back, and isn't too short for its place, so the page itself moved it on.
          place.tops.set(element, element.scrollTop);
        } else {
          element.scrollTop = top;
        }
      }
      await new Promise(requestAnimationFrame);
    }
  };

  window.addEventListener('scroll', (event) => {
    if (width() !== last || covered()) return;
    if (!touched && performance.now() < settledAt) return;
    const element = event.target === document ? document.scrollingElement : event.target;
    if (!(element instanceof Element)) return;
    const same = kept?.width === last && kept.page === location.href;
    const tops = new Map(same ? [...kept.tops].filter(([old]) => old.isConnected) : []);
    kept = { width: last, page: location.href, tops: tops.set(element, element.scrollTop) };
  }, { capture: true, passive: true });
  for (const name of ['pointerdown', 'touchmove', 'wheel', 'keydown']) {
    window.addEventListener(name, () => { touched = true; }, { capture: true, passive: true });
  }
  window.addEventListener('resize', () => {
    if (width() === last) return;
    last = width();
    putBack();
  });
  // This runs before the page has a layout, so its first width is read once there is one.
  const begin = () => { if (!last) last = width(); };
  document.addEventListener('DOMContentLoaded', () => {
    begin();
    new MutationObserver(() => { if (!covered()) putBack(); })
      .observe(document.documentElement, { attributeFilter: [COVER] });
  });
  window.addEventListener('load', begin);
})();
"""
