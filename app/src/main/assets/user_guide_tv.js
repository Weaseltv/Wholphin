/*
 * WeaselPlex TV: remote-control fixes for the in-app user guide (Settings > Help > Official user guide).
 *
 * UserGuideDialog (UserGuide.kt) runs this file after every guide page loads. The guide is a Zensical
 * (Material for MkDocs) site made for mouse and touch; on a TV the WebView moves focus with Chromium's
 * spatial navigation instead, which trips over three things:
 *
 * 1. Focus rings were cut off. The sidebars scroll, so they clip anything drawn outside them, and the
 *    "On this page" column runs to the right edge of the screen.
 * 2. OK on an "On this page" entry jumped to the section but dropped focus (Chromium clears focus when
 *    it scrolls to a heading that can't take focus), so the next press started again from the top.
 * 3. OK on the menu button did nothing. Zensical clicks a focused <label> when Enter is pressed, and
 *    spatial navigation clicks it again on the key press: two clicks turn the drawer's checkbox on and
 *    straight back off. The light/dark toggle did switch, but left focus on its hidden radio button.
 *
 * The app also calls window.__weaselPlexTv.back() on BACK: it closes whatever is open over the page
 * (search, image viewer, menu drawer) and returns true, or returns false so the app goes back a page.
 *
 * The page may be loaded or finished more than once, so running this file again does nothing.
 * Selectors that depend on Zensical's markup are marked "Zensical".
 */
(function () {
  "use strict";
  if (window.__weaselPlexTv) return;

  var STYLE_ID = "weaselplex-tv-style";
  var STYLE = [
    // One ring for everything that can take focus, drawn with a fixed width and gap so it is always
    // the same size. !important because the theme turns outlines off for elements it thinks were
    // focused by mouse.
    ":where(a, button, label, summary, input, select, textarea, [tabindex]):focus-visible,",
    ":where(a, button, label, summary, input, select, textarea, [tabindex]).focus-visible {",
    "  outline: 2px solid var(--md-accent-fg-color, #d4f63f) !important;",
    "  outline-offset: 2px !important;",
    "}",
    // Rounded like the ring the WebView drew before, without changing elements that have their own shape.
    ":where(a, button, label, summary, [tabindex]):where(:focus-visible, .focus-visible) {",
    "  border-radius: 0.2rem;",
    "}",
    // Zensical: the sidebars, the menu drawer and the row of tabs above some steps scroll, so a ring
    // drawn outside an entry is cut off. Draw it just inside the entry instead.
    ".md-sidebar :focus-visible, .md-sidebar .focus-visible,",
    ".tabbed-labels > label:focus-visible, .tabbed-labels > label.focus-visible {",
    "  outline-offset: -2px !important;",
    "}",
    // Zensical: keep "On this page" as far from the right edge of the screen as the page text is from
    // the left.
    ".md-sidebar--secondary .md-sidebar__scrollwrap {",
    "  margin-inline-end: 0.8rem;",
    "}",
    // Zensical: the breadcrumb row ("Home > Start here") scrolls too. Give it room for the ring
    // without moving it.
    ".md-path {",
    "  padding: 1.2rem 0.2rem 0.2rem;",
    "  margin: 0.4rem 0.6rem -0.2rem;",
    "}",
    // Zensical: the Previous / Next links at the bottom sit against the screen edges. Line them up
    // with the page text instead.
    ".md-footer__inner {",
    "  padding-inline: 0.8rem;",
    "}",
  ].join("\n");

  function addStyle() {
    if (document.getElementById(STYLE_ID)) return;
    var style = document.createElement("style");
    style.id = STYLE_ID;
    style.textContent = STYLE;
    (document.head || document.documentElement).appendChild(style);
  }

  // Shown on screen with a size, so focus there is something the member can see.
  function isShown(el) {
    if (!el || !el.isConnected) return false;
    var rect = el.getBoundingClientRect();
    if (rect.width < 1 || rect.height < 1) return false;
    return getComputedStyle(el).visibility !== "hidden";
  }

  function focusOn(el) {
    if (!el) return false;
    // The page shouldn't jump: the element is on screen already, or in the drawer that is sliding in.
    el.focus({ preventScroll: true });
    return document.activeElement === el;
  }

  var FOCUSABLE = "a[href], button:not([disabled]), label[for], summary, [tabindex]:not([tabindex='-1'])";

  // Zensical: the menu drawer is a checkbox (#__drawer) that slides in the navigation sidebar. The
  // sections in it open in place, like a list that expands, so they need no help.
  function drawerToggle() {
    return document.querySelector("input[data-md-toggle='drawer']");
  }

  function drawerPanel() {
    return document.querySelector(".md-sidebar--primary");
  }

  // The first entry in the drawer. Its title ("WeaselPlex Guide") is a label for the drawer's checkbox
  // and closes it, so it isn't an entry.
  function firstDrawerEntry() {
    var drawer = drawerToggle();
    var panel = drawerPanel();
    if (!drawer || !panel) return null;
    var candidates = panel.querySelectorAll(FOCUSABLE);
    for (var i = 0; i < candidates.length; i++) {
      var title = candidates[i].closest("label[for]");
      if (title && title.htmlFor === drawer.id) continue;
      if (isShown(candidates[i])) return candidates[i];
    }
    return null;
  }

  // The menu button. The full-screen shade behind the open drawer is a label for it too, but not a button.
  function drawerButton() {
    var drawer = drawerToggle();
    var panel = drawerPanel();
    var labels = document.querySelectorAll("label[for]");
    for (var i = 0; i < labels.length; i++) {
      var label = labels[i];
      if (!drawer || label.htmlFor !== drawer.id || label.getAttribute("aria-hidden") === "true") continue;
      if (panel && panel.contains(label)) continue;
      if (isShown(label)) return label;
    }
    return null;
  }

  var selfClick = false;
  var lastLabel = null;
  var lastLabelTime = 0;

  function activateLabel(label) {
    var control = label.control || document.getElementById(label.htmlFor);
    var wasChecked = control ? control.checked : null;
    selfClick = true;
    try {
      label.click();
    } finally {
      selfClick = false;
    }
    lastLabel = label;
    lastLabelTime = Date.now();
    if (!control) return;

    // Opening the drawer goes to its first entry; closing it (its title, or the shade) goes back to the
    // menu button.
    if (control === drawerToggle() && control.checked !== wasChecked) {
      if (focusOn(control.checked ? firstDrawerEntry() : drawerButton())) return;
    }

    // Anything else: keep focus where the member can see it. Clicking a label focuses its control, which
    // may be hidden, and the light/dark toggle swaps in a different label for the other mode.
    var active = document.activeElement;
    if (active && active !== document.body && active !== control && isShown(active)) return;
    if (isShown(label)) {
      focusOn(label);
      return;
    }
    var siblings = label.parentElement ? label.parentElement.querySelectorAll("label[for]") : [];
    for (var i = 0; i < siblings.length; i++) {
      if (isShown(siblings[i]) && focusOn(siblings[i])) return;
    }
  }

  function onKeyDown(event) {
    // OK on the remote arrives as Enter.
    if ((event.key !== "Enter" && event.keyCode !== 13) || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) {
      return;
    }
    var label = event.target;
    if (!(label instanceof HTMLLabelElement) || !label.htmlFor) return;
    // Handle Enter on a label here, once, instead of letting the theme and the WebView each click it.
    event.preventDefault();
    event.stopImmediatePropagation();
    if (!event.repeat) activateLabel(label);
  }

  // A link to a place on this page (an "On this page" entry, a heading's permalink).
  function isInPageLink(link) {
    var url;
    try {
      url = new URL(link.href, location.href);
    } catch (e) {
      return false;
    }
    return (
      !!url.hash && url.origin === location.origin && url.pathname === location.pathname && url.search === location.search
    );
  }

  function restoreFocus(link) {
    var active = document.activeElement;
    if ((!active || active === document.body) && link.isConnected) focusOn(link);
  }

  // Follows an in-page link the way the browser does, so the theme still scrolls the heading clear of
  // its header and opens anything collapsed around it. Two differences: it replaces the history entry
  // instead of adding one, so BACK leaves the page rather than stepping back through sections, and it
  // puts focus back on the link, which the browser clears when the heading itself can't take focus.
  function followInPage(link) {
    location.replace(link.href);
    restoreFocus(link);
    // In case this WebView finishes the jump after returning.
    setTimeout(function () {
      restoreFocus(link);
    }, 0);
  }

  var lightboxOpener = null;

  function onClick(event) {
    var target = event.target instanceof Element ? event.target : null;
    if (!target) return;

    // A second click on a label we just handled (some WebView versions click on key up as well).
    var label = target.closest("label[for]");
    if (label && !selfClick && label === lastLabel && Date.now() - lastLabelTime < 500) {
      event.preventDefault();
      event.stopImmediatePropagation();
      return;
    }

    if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
      return;
    }
    var link = target.closest("a[href]");
    // Links the theme builds and clicks itself are not on the page, and links inside labels belong to
    // the label (Zensical's content tabs).
    if (!link || !link.isConnected || link.closest("label") || (link.target && link.target !== "_self")) return;
    if (link.classList.contains("glightbox")) {
      // Zensical: images open in GLightbox, which takes focus away; BACK closes it and returns here.
      lightboxOpener = link;
      return;
    }
    if (!isInPageLink(link)) return;
    event.preventDefault();
    followInPage(link);
  }

  function findOpenDialog(root) {
    var dialog = root.querySelector("dialog[open]");
    if (dialog) return dialog;
    var all = root.querySelectorAll("*");
    for (var i = 0; i < all.length; i++) {
      if (all[i].shadowRoot) {
        dialog = findOpenDialog(all[i].shadowRoot);
        if (dialog) return dialog;
      }
    }
    return null;
  }

  function back() {
    // Zensical's search is a <dialog> in a shadow root. Ask it to cancel, as Escape would.
    var dialog = findOpenDialog(document);
    if (dialog) {
      var cancel = new Event("cancel", { cancelable: true });
      dialog.dispatchEvent(cancel);
      if (!cancel.defaultPrevented) dialog.close();
      return true;
    }
    // Zensical: GLightbox image viewer.
    var close = document.querySelector(".glightbox-container .gclose");
    if (close && isShown(close)) {
      close.click();
      if (lightboxOpener && lightboxOpener.isConnected) focusOn(lightboxOpener);
      return true;
    }
    // Zensical: menu drawer.
    var drawer = drawerToggle();
    if (drawer && drawer.checked) {
      drawer.click();
      focusOn(drawerButton());
      return true;
    }
    return false;
  }

  // While the drawer is open it covers the page, so keep focus in it: spatial navigation would
  // otherwise move to whatever is behind it.
  function onFocusIn(event) {
    var drawer = drawerToggle();
    var panel = drawerPanel();
    if (!drawer || !drawer.checked || !panel || panel.contains(event.target)) return;
    var from = event.relatedTarget;
    focusOn(from instanceof Element && panel.contains(from) ? from : firstDrawerEntry());
  }

  addStyle();
  window.addEventListener("keydown", onKeyDown, true);
  window.addEventListener("click", onClick, true);
  document.addEventListener("focusin", onFocusIn, true);
  window.__weaselPlexTv = { back: back };
})();
