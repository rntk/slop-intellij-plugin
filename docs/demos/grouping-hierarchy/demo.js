// Scene script of the Grouping hierarchy demo. Format: tools/demos/README.md.
// Clip times are seconds in the trimmed clip; boxes and camera rectangles are pixels of the 1920x1080 recording.
// The clip joins these seconds of grouping_hierarchy_view_summaries_generation.webm, without the waiting in between:
// 0.6-3.7, 4.1-6.1, 12.2-14.4, 21.6-23.4, 24-26, 35.4-38.4, 41-44.8, 62.4-64.8, 118-120.4, 141-144, 149.6-152.9
window.DEMO = {
  clip: ['clip.webm', 'clip.mp4'],
  steps: '#steps',
  scenes: [
    {
      title: '78 changed files. Where do you start?',
      dur: 4,
      card: `
        <h2 data-in="0">78 changed files. Where do you start?</h2>
        <p data-in="0.7">How the Grouping hierarchy turns a long file list into a few topics you can review one by one.</p>`,
    },
    {
      title: 'What grouping means',
      dur: 8.5,
      card: `
        <h2 class="small" data-in="0">A folder says where code is. A group says why it changed.</h2>
        <div class="demo-pair">
          <div class="demo-file" style="background:#2f343c;color:#d3d7dd" data-in="1">Two changed files<b>package.json<br>package-lock.json</b></div>
          <div class="demo-link" data-in="2.6"></div>
          <div class="demo-file new" data-in="3">Dependencies cleanup<b>ESLint plugins removal</b></div>
        </div>
        <p data-in="4.4">A language model puts files with the same intent together, and names each group from broad to specific.</p>`,
    },
    {
      title: 'Open Grouping, then Hierarchy',
      text: 'The 78 files of this change are already sorted into 68 groups, nested inside each other.',
      dur: 8,
      clip: [0, 3],
      wait: 2.6,
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 1, to: [1000, 200, 860] }, { at: 4, to: [0, 60, 1100] }],
      cues: [
        { at: 1.9, until: 3.7, box: [1346, 281, 245, 192], label: 'Files by shared intent', side: 'bottom' },
        { at: 5, box: [64, 147, 338, 119], label: 'Broad to specific', side: 'right' },
      ],
      taps: [{ at: 3.6, x: 1447, y: 402 }, { at: 7.3, x: 215, y: 195 }],
    },
    {
      title: 'Read it from left to right',
      text: 'Broad topics come first, then narrower ones. Each branch ends in files, with a summary beside them.',
      dur: 10.5,
      clip: [3.3, 5],
      camera: [{ at: 0, to: [0, 0, 1920] }],
      cues: [
        { at: 1.2, until: 4.2, box: [51, 122, 380, 914], label: 'The broad reason', side: 'right' },
        { at: 4.2, until: 7.2, box: [439, 122, 767, 914], label: 'More specific groups', side: 'right' },
        { at: 7.2, box: [1215, 122, 670, 163], label: 'The files and what changed', side: 'bottom' },
      ],
    },
    {
      title: 'Ask for the missing summaries',
      text: 'The files already have summaries, but many groups do not. Fill summaries writes them in the background.',
      dur: 8,
      clip: [5.2, 7.2],
      wait: 2.5,
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 0.5, to: [36, 60, 960] }, { at: 4.3, to: [960, 540, 960] }],
      taps: [{ at: 2.9, x: 640, y: 90 }],
      cues: [
        { at: 1.5, until: 3.9, box: [557, 75, 93, 25], label: 'Only writes what is missing', side: 'bottom' },
        { at: 5.3, box: [1410, 1054, 434, 25], label: 'Keep reviewing meanwhile', side: 'top' },
      ],
    },
    {
      title: 'Fold everything to the main topics',
      text: 'Level 1 leaves six topics on the screen. A group still waiting for its summary lists its files instead.',
      dur: 8,
      clip: [7.4, 9],
      wait: 1.5,
      camera: [{ at: 0, to: [36, 60, 1100] }],
      taps: [{ at: 2.2, x: 392, y: 114 }],
      cues: [
        { at: 3.2, until: 5.5, box: [51, 122, 380, 503], label: '78 files, six topics', side: 'right' },
        { at: 5.5, box: [438, 295, 380, 26], label: 'No summary yet: file names', side: 'bottom' },
      ],
    },
    {
      title: 'Unfold only what you need',
      text: 'Select the arrow on a topic to see what it consists of. The other topics stay folded.',
      dur: 6.5,
      clip: [9.25, 11],
      wait: 1.15,
      camera: [{ at: 0, to: [36, 60, 1100] }, { at: 3, to: [36, 60, 1500] }],
      taps: [{ at: 2.2, x: 70, y: 395 }],
      cues: [{ at: 3.6, box: [439, 377, 380, 503], label: 'Styles cleanup, in six parts', side: 'top' }],
    },
    {
      title: 'Take one group to its diffs',
      text: 'Right-click a group and choose Open on diffs wall. You get the diffs of that group and nothing else.',
      dur: 8.5,
      clip: [11.8, 14.1],
      wait: 2.4,
      camera: [{ at: 0, to: [600, 80, 1000] }, { at: 4.3, to: [0, 0, 1920] }],
      cues: [
        { at: 1.1, until: 3.5, box: [900, 286, 130, 20], label: 'Only this group', side: 'right' },
        { at: 5.6, box: [41, 69, 541, 21], label: 'Two files, both unviewed', side: 'right' },
      ],
      taps: [{ at: 3.3, x: 960, y: 296 }],
    },
    {
      title: 'Mark the diffs as viewed',
      text: 'Done reading? Mark all viewed. The wall shows only unviewed files, so it empties.',
      dur: 7.5,
      clip: [14.3, 16.9],
      wait: 2,
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 0.5, to: [36, 40, 1200] }],
      cues: [
        { at: 1.2, until: 2.9, box: [810, 68, 117, 23], label: 'Both files at once', side: 'bottom' },
        { at: 4.7, box: [878, 395, 162, 58], label: 'Nothing left to read here', side: 'bottom' },
      ],
      taps: [{ at: 2.6, x: 850, y: 88 }],
    },
    {
      title: 'The hierarchy already knows',
      text: 'Viewed marks are shared between views. Dependencies cleanup is gone, and 76 files are left.',
      dur: 8.5,
      clip: [17.4, 17.8],
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 1, to: [36, 60, 1100] }],
      cues: [
        { at: 2.1, until: 5.2, box: [893, 79, 61, 22], label: 'It was 78', side: 'bottom' },
        { at: 5.2, box: [212, 75, 127, 25], label: 'Turn off to see viewed files again', side: 'bottom' },
      ],
    },
    {
      title: 'Or mark a whole group right here',
      text: 'Reviewed on a group marks every file in it. Clear the checkbox to make them unviewed again.',
      dur: 8.5,
      clip: [18.1, 20.2],
      wait: 2.4,
      camera: [{ at: 0, to: [36, 60, 1200] }],
      cues: [
        { at: 0.9, until: 3.4, box: [437, 290, 380, 232], label: 'Options UI, 3 files', side: 'bottom' },
        { at: 4.8, box: [51, 207, 380, 78], label: 'Was 26 files, now 23', side: 'bottom' },
      ],
      taps: [{ at: 3.4, x: 560, y: 354 }],
    },
    {
      title: 'Later: fold a group, read its summary',
      text: 'The group summaries are ready. Fold Chat, and one short text stands in for its nine files.',
      dur: 8.5,
      clip: [20.5, 22.6],
      wait: 1.8,
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 4.2, to: [430, 80, 1456] }],
      cues: [{ at: 5.1, box: [826, 211, 1060, 44], label: 'Nine files in two sentences', side: 'bottom' }],
      taps: [{ at: 2.8, x: 457, y: 224 }],
    },
    {
      title: 'Get the whole change on one screen',
      text: 'Back to level 1. Every topic now says what it does, where file names stood before.',
      dur: 8.5,
      clip: [22.9, 25.6],
      wait: 1,
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 3.4, to: [36, 60, 1500] }],
      cues: [{ at: 4.4, box: [438, 122, 1098, 418], label: 'A summary for every topic', side: 'bottom' }],
      taps: [{ at: 2.1, x: 385, y: 110 }],
    },
    {
      title: 'Go deeper where it matters',
      text: 'Unfold the biggest topic, and each part of it has its own summary too. Read down to the files, or stop here.',
      dur: 8,
      clip: [25.95, 28.9],
      wait: 1.25,
      camera: [{ at: 0, to: [0, 0, 1920] }],
      cues: [{ at: 5, box: [439, 115, 1446, 921], label: 'One summary per part', side: 'left' }],
      taps: [{ at: 1.9, x: 68, y: 905 }],
    },
    {
      title: 'When to use it',
      dur: 8.5,
      card: `
        <h2 class="small" data-in="0">Open the Grouping hierarchy when</h2>
        <ul>
          <li data-in="0.6"><b>A change has several goals</b> and you want to review them one at a time</li>
          <li data-in="1.6"><b>You did not write it</b> and need the big picture before the diffs</li>
          <li data-in="2.6"><b>The review takes several sittings</b> and you want to see what is left</li>
        </ul>
        <p data-in="4">Insight Workbench: Diff Review → Grouping → Hierarchy</p>`,
    },
  ],
};
