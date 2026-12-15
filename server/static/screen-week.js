// Design 161 §7.1: the Skjermtid card's ‹ › and bars are plain GET links (they work without JS). With JS a tap swaps
// the page in place (design 103's `handySwap.refresh`) and replaces the address, so the place stays and Back doesn't
// gather an entry per tap. A page that can't be swapped follows the link. ES5 (Safari 14, Chrome 80).
(function () {
    "use strict";
    document.addEventListener("click", function (event) {
        var link = event.target && event.target.closest ? event.target.closest("a[data-st-link]") : null;
        if (!link || event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey ||
            event.altKey) return;
        var swap = window.handySwap;
        if (!swap || typeof swap.refresh !== "function" || !window.history || !history.replaceState) return;
        var href = link.getAttribute("href");
        var taken = false;
        try {
            taken = !!swap.refresh(href, {
                fallback: function () { window.location.href = href; }
            });
        } catch (e) {
            taken = false;
        }
        // Only a swap that was taken replaces the address; otherwise the link navigates as a plain link.
        if (!taken) return;
        event.preventDefault();
        try {
            history.replaceState(history.state, "", href);
        } catch (e) {}
    });
})();
