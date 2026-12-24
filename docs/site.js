// The site used to be a single page. Send links to its old sections to the pages that replaced them.
const legacySections = {
  "#start": "views/start.html",
  "#install": "views/install.html",
  "#context-picker": "views/context-picker.html",
  "#canvas": "views/canvas-sessions.html",
  "#exploring": "views/constructs.html",
  "#more": "#diff-review",
};

const destination = legacySections[window.location.hash];
if (destination) window.location.replace(destination);
