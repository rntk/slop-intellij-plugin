# Insight Workbench docs

The GitHub Pages site serves the static files in `docs/`. From the repository root, regenerate the pages with Node.js. The generator needs no packages.

```sh
node scripts/docs/build.mjs
node scripts/docs/build.mjs --check
node scripts/docs/check-links.mjs
```

Commit the generated files in `docs/` with the source changes in `scripts/docs/`. `--check` compares the checked-out output to the content and verifies the referenced screenshots and tour assets. `check-links.mjs` checks local links and fragments in generated pages and hand-authored demos, along with local media and CSS assets and each demo's clip files.

## Structure

Each review mode has a hub with the same tiles as the plugin, sorted into groups by what the reader wants to do: understand, read, find, or measure. The sidebar uses the same groups. There are two kinds of page below a hub:

- **Category pages** are menus. The tiles of their subviews come right after the introduction. They have no screenshots or demos; the generator stops with an error if one is added.
- **View pages** explain one view: what it shows, when to use it, a screenshot, and the steps.

Keep the pages quiet: use space rather than boxes and lines to separate sections, and label exceptions only. For example, a view that needs an AI model is labelled, and one that needs nothing is not.

| Page | Output |
| --- | --- |
| Diff Review hub | `docs/index.html` |
| Code Review hub | `docs/code-review.html` |
| Diff Review details | `docs/views/` |
| Code Review details | `docs/views/code/` |

When the plugin's hub changes, update `groups` for that mode in [build.mjs](build.mjs) so that every tile is in one group. `tools` and `guidePages` list the other two hub sections and the sidebar of the pages in them.

On detail pages, the sidebar follows the article in the markup. `docs/style.css` places it on the left on wide screens; on narrow ones it stays below the article, and the Contents link in the header jumps to it.

## Add a view or guide

Add a slug to the default export of [structure.mjs](structure.mjs), [analysis.mjs](analysis.mjs), or [guides.mjs](guides.mjs), then register it:

- For a top-level view, add the slug to one of the mode's `groups`.
- For a subview, add the slug to the parent view's `children`. Put subviews exclusive to one mode in `restrictedMode` in the generator.
- For a guide, add the slug to `guidePages`.
- Choose the tile icon in `viewIcons` in [icons.mjs](icons.mjs). Subviews fall back to their category's icon.

| Field | Content |
| --- | --- |
| `title`, `description` | Page heading and introduction. |
| `tile` | Short text for the view's tile. Defaults to `description`. |
| `useWhen` | One sentence on when the view helps. |
| `needs` | `none`, `model`, or `decisions`: what must be configured first. Subviews don't inherit it. |
| `steps`, `note` | Instructions and a closing remark. |
| `children`, `related` | Slugs of subviews and of pages to link under See also. |
| `images`, `tours` | Screenshots and video tours, described below. |

All fields except `title` and `description` are optional. To override a field for one mode, add `ByMode` to its name, for example `descriptionByMode: { diff: "Compare both revisions." }`. Text supports inline backticks for code and double asterisks for emphasis.

## Add a screenshot or tour

- Save screenshots as WebP in `docs/img/` (the generator reads their size from the file) and add a pair of the filename and caption to the view's `images`. The first image appears near the top and the rest under More screenshots. Show a screenshot only on the page of the view it depicts. Images open at full size when selected.
- Crop screenshots to the view, without the IDE window around it, and scale them so that a full view is about 1600 pixels wide. Keep each one under 200 KB.
- Save the tour's `index.html` and `poster.webp` under `docs/demos/<slug>/`. Add its title and caption to the generator's `tours` object, then add its slug to the `tours` array of the associated views and the guided tours listing in [guides.mjs](guides.mjs).

View pages link to their tours by title; only the guided tours page shows the posters. For views without media, include a brief description, requirements and a few practical steps.

## Hand-written files

`docs/style.css`, `docs/site.js` (redirects from the anchors of the old one-page site) and the demo pages in `docs/demos/` are not generated. Demo pages repeat the generated header and footer, so update them by hand when those change.
