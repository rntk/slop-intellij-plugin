// Scene script of the Moves demo. Format: tools/demos/README.md.
// Clip times are seconds in the trimmed clip; boxes and camera rectangles are pixels of the 1920x1080 recording.
window.DEMO = {
  clip: ['clip.webm', 'clip.mp4'],
  steps: '#steps',
  scenes: [
    {
      title: 'Moved or rewritten?',
      dur: 5,
      card: `
        <h2 data-in="0">Moved or rewritten?</h2>
        <p data-in="0.7">How the Moves view shows which code in a refactoring only changed its address, and which code really changed.</p>`,
    },
    {
      title: 'The problem with refactoring diffs',
      dur: 10,
      card: `
        <h2 class="small" data-in="0">A diff shows moved code as two unrelated changes</h2>
        <div class="demo-pair">
          <div class="demo-file gone" data-in="1">pipeline/summaryTreeModel.js<b>152 lines removed</b></div>
          <div class="demo-link" data-in="5"></div>
          <div class="demo-file new" data-in="2.2">domain/summaryTreeModel.js<b>152 lines added</b></div>
        </div>
        <p data-in="3.4">So you read the same code twice, and compare it from memory.</p>
        <p data-in="5.4">Moves draws the missing line between them.</p>`,
    },
    {
      title: 'Start a diff review',
      text: 'Choose what to compare. Here it is the uncommitted changes: 64 files, too many to keep in your head.',
      dur: 8.5,
      clip: [0, 2.2],
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 1.2, to: [0, 30, 1000] }, { at: 4.8, to: [0, 500, 1000] }],
      cues: [
        { at: 2, until: 4.8, box: [46, 95, 905, 90], label: 'Or pick a branch or a commit', side: 'bottom' },
        { at: 5.7, box: [712, 984, 235, 31], label: 'Start the review', side: 'left' },
      ],
      taps: [{ at: 7.4, x: 830, y: 999 }],
    },
    {
      title: 'Open Moves from the hub',
      text: 'Each tile is a different way to look at the same change. The Moves tile has already found 19 moved blocks.',
      dur: 7.5,
      clip: [2.9, 4.1],
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 2, to: [1060, 250, 860] }],
      cues: [{ at: 2.9, box: [1601, 485, 249, 147], label: 'Finds code that switched files', side: 'bottom' }],
      taps: [{ at: 6.4, x: 1725, y: 560 }],
    },
    {
      title: 'Read the chart from left to right',
      text: 'Each line is code that left one file and arrived in another. The thicker the line, the more lines of code moved.',
      dur: 13,
      clip: [4.5, 6.8],
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 1.2, to: [36, 70, 960] }],
      cues: [
        { at: 2.2, until: 5.2, box: [50, 214, 312, 302], label: 'Before: files that lost code', side: 'bottom' },
        { at: 5.2, until: 8.4, box: [534, 152, 290, 428], label: 'After: files that received it', side: 'top' },
        { at: 8.4, box: [390, 78, 264, 24], label: 'The whole refactoring in one sentence', side: 'bottom' },
      ],
    },
    {
      title: 'Select a line to compare both ends',
      text: 'The old place opens on top and the new place below, both scrolled to the moved code. No searching, no switching tabs.',
      dur: 10,
      clip: [6.5, 8.7],
      wait: 1.2,
      camera: [{ at: 0, to: [36, 70, 960] }, { at: 2.6, to: [0, 0, 1920] }],
      taps: [{ at: 1, x: 450, y: 221 }],
      cues: [
        { at: 3.8, until: 6.8, box: [844, 142, 1026, 442], label: 'Moved from', side: 'top' },
        { at: 6.8, box: [844, 595, 1026, 442], label: 'Moved to', side: 'left' },
      ],
    },
    {
      title: 'Spot what changed along the way',
      text: 'The code matches; line 1 does not. The import path is shorter because the file now sits one folder higher.',
      dur: 9.5,
      clip: [8.0, 8.7],
      camera: [{ at: 0, to: [840, 140, 960] }, { at: 4.6, to: [840, 590, 960] }],
      cues: [
        { at: 1.1, until: 4.6, box: [900, 259, 556, 24], label: 'Before: ../../shared', side: 'right' },
        { at: 5.6, box: [908, 712, 532, 24], label: 'After: ../shared', side: 'right' },
      ],
    },
    {
      title: 'Focus on one file',
      text: 'A file that was split up needs a closer look. Pick it in the Source list to hide everything else.',
      dur: 8.5,
      clip: [11.3, 16],
      wait: 2.4,
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 0.4, to: [36, 60, 900] }],
      cues: [{ at: 0.9, until: 3, box: [54, 76, 316, 27], label: 'Choose a file here', side: 'bottom' }],
      taps: [{ at: 2.6, x: 210, y: 89 }],
    },
    {
      title: 'See where every part went',
      text: 'Half of hierarchyUtils.js went to one file and 10% to another. 38% stayed where it was.',
      dur: 10,
      clip: [15.6, 16.6],
      camera: [{ at: 0, to: [36, 70, 1000] }],
      cues: [
        { at: 1.2, until: 5.4, box: [536, 161, 196, 25], label: 'The biggest move', side: 'right' },
        { at: 5.4, box: [536, 236, 98, 25], label: 'Only 3% is really gone', side: 'right' },
      ],
    },
    {
      title: 'Review what did not move',
      text: 'Select Stayed or Removed to open the source file at that code. This is where a refactoring can hide a real change.',
      dur: 9,
      clip: [16.4, 18.6],
      wait: 0.8,
      camera: [{ at: 0, to: [36, 70, 1000] }, { at: 3, to: [0, 0, 1920] }],
      taps: [{ at: 0.5, x: 600, y: 198 }],
      cues: [{ at: 4.2, box: [844, 150, 1026, 888], label: 'What stayed or was removed', side: 'left' }],
    },
    {
      title: 'Not sure? Verify the move',
      text: 'Moves are found by comparing text, so no AI model is needed. For a second opinion, Verify move asks the Decisions API you configured.',
      dur: 9,
      clip: [19.2, 20.6],
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 0.8, to: [836, 110, 760] }],
      cues: [{ at: 1.9, box: [975, 124, 72, 22], label: 'Judges both sides and their context', side: 'bottom' }],
    },
    {
      title: 'When to use Moves',
      dur: 10,
      card: `
        <h2 class="small" data-in="0">Open Moves when</h2>
        <ul>
          <li data-in="0.6"><b>A file was split up</b> and you want to know where each part went</li>
          <li data-in="1.6"><b>Folders were reorganised</b> and the diff is long but should change nothing</li>
          <li data-in="2.6"><b>An AI agent refactored your code</b> and you want to check that nothing got lost</li>
        </ul>
        <p data-in="4">Insight Workbench: Diff Review → Moves</p>`,
    },
  ],
};
