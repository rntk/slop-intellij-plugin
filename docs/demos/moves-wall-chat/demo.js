// Scene script of the "move to answer" demo. Format: tools/demos/README.md.
// Clip times are seconds in the trimmed clip; boxes and camera rectangles are pixels of the 1920x1080 recording.
// The clip joins these seconds of moves_diffs_wall_chat.webm, without the waiting in between:
// 0.4-2.4, 6.4-11.4, 13.4-15.4, 19-30.4, 46.6-49.6, 63.4-66, 69.4-73, 78.4-81.4, 89.5-93.4
window.DEMO = {
  clip: ['clip.webm', 'clip.mp4'],
  steps: '#steps',
  scenes: [
    {
      title: 'This code moved. But why?',
      dur: 4.5,
      card: `
        <h2 data-in="0">This code moved. But why?</h2>
        <p data-in="0.7">How to go from one moved block to an explanation you can check, without leaving the review.</p>`,
    },
    {
      title: 'The problem with a single move',
      dur: 8,
      card: `
        <h2 class="small" data-in="0">Knowing where code went is only half of the review</h2>
        <div class="demo-pair">
          <div class="demo-file gone" data-in="0.8">popup/popup.js<b>3 constants left</b></div>
          <div class="demo-link" data-in="2.2"></div>
          <div class="demo-file new" data-in="1.5">runtime/recordChanges.js<b>3 constants arrived</b></div>
        </div>
        <p data-in="3">What else changed around them? Does it still behave the same?</p>
        <p data-in="4.8">Put both files on one wall, and ask.</p>`,
    },
    {
      title: 'Start in Moves',
      text: 'This change has 56 files. Moves found 23 blocks of code that switched files.',
      dur: 6.5,
      clip: [0, 0.8],
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 1.6, to: [1060, 250, 860] }],
      cues: [{ at: 2.5, box: [1601, 485, 249, 147], label: 'Open the Moves tile', side: 'bottom' }],
      taps: [{ at: 5.7, x: 1725, y: 560 }],
    },
    {
      title: 'Pick a move you want to understand',
      text: 'Three constants left popup.js for recordChanges.js. Two got new names, and Moves still found them.',
      dur: 10,
      clip: [2.3, 4],
      wait: 1.8,
      camera: [{ at: 0, to: [36, 70, 960] }, { at: 3.2, to: [844, 335, 1036] }],
      taps: [{ at: 1.8, x: 442, y: 359 }],
      cues: [
        { at: 4.4, until: 7.3, box: [848, 366, 1010, 73], label: 'Before, in popup.js', side: 'bottom' },
        { at: 7.3, box: [848, 807, 1010, 73], label: 'After, in recordChanges.js', side: 'top' },
      ],
    },
    {
      title: 'Open the move on the Diffs wall',
      text: 'You see all changes in both files, not only the moved lines. Each card starts with a summary.',
      dur: 10.5,
      clip: [4.6, 6.8],
      wait: 2.4,
      camera: [{ at: 0, to: [1100, 70, 780] }, { at: 3.4, to: [0, 0, 1920] }, { at: 4.8, to: [36, 60, 960] }],
      taps: [{ at: 2.9, x: 1721, y: 127 }],
      cues: [
        { at: 0.9, until: 3.1, box: [1670, 118, 103, 19], label: 'Both files, one click', side: 'bottom' },
        { at: 5.7, until: 8, box: [40, 70, 252, 20], label: 'Only the files of this move', side: 'bottom' },
        { at: 8, box: [58, 146, 888, 48], label: 'What changed in this file', side: 'bottom' },
      ],
    },
    {
      title: 'Open a chat about the wall',
      text: 'Every diff on the wall is already in its context. Nothing to copy or attach.',
      dur: 7.5,
      clip: [7, 8.7],
      wait: 2.6,
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 0.5, to: [920, 60, 964] }],
      taps: [{ at: 2.9, x: 1098, y: 80 }],
      cues: [
        { at: 1.4, until: 3.1, box: [998, 69, 200, 22], label: 'Chat about what you see', side: 'bottom' },
        { at: 4.2, box: [1484, 153, 380, 56], label: 'What the chat can read', side: 'left' },
      ],
    },
    {
      title: 'Ask in plain words',
      text: 'You need not name files or lines: "these diffs" is clear enough.',
      dur: 6.5,
      clip: [9, 14.9],
      camera: [{ at: 0, to: [1300, 480, 580] }, { at: 5.2, to: [1130, 100, 750] }],
    },
    {
      title: 'It looks beyond the wall',
      text: 'The chat searches the change and reads other files when it needs them. You can see each lookup.',
      dur: 8.5,
      clip: [14.9, 20.3],
      camera: [{ at: 0, to: [1130, 100, 750] }],
      cues: [{ at: 5.7, box: [1482, 287, 316, 92], label: 'What it looked up', side: 'left' }],
    },
    {
      title: 'Get the reason, not just the diff',
      text: 'The move is one part of a larger refactoring: the popup and the Options page now share the same rules.',
      dur: 9,
      clip: [20.4, 23.3],
      camera: [{ at: 0, to: [1130, 330, 750] }],
      cues: [{ at: 1.5, box: [1482, 419, 372, 121], label: 'Why the code moved', side: 'left' }],
    },
    {
      title: 'Select a name to see its code',
      text: 'Names in the answer are links. This one lives in a file that was not on the wall yet, so the wall adds it.',
      dur: 10,
      clip: [23.5, 25.8],
      wait: 2.6,
      camera: [{ at: 0, to: [1130, 200, 750] }, { at: 3.9, to: [36, 90, 1440] }],
      taps: [{ at: 3.4, x: 1605, y: 377 }],
      cues: [
        { at: 1, until: 3.3, box: [1527, 367, 154, 20], label: 'A name from the answer', side: 'left' },
        { at: 5.2, until: 8, box: [59, 235, 1386, 41], label: 'A new card on the wall', side: 'bottom' },
        { at: 8, box: [59, 627, 1386, 26], label: 'Scrolled to the definition', side: 'bottom' },
      ],
    },
    {
      title: 'Keep the wall small',
      text: 'Done with a file you added? Remove it, and you are back at the two files you started with.',
      dur: 8.5,
      clip: [26, 29.4],
      wait: 1,
      camera: [{ at: 0, to: [1000, 60, 880] }, { at: 3.7, to: [0, 0, 1920] }, { at: 4.9, to: [36, 60, 960] }],
      taps: [{ at: 1.1, x: 1417, y: 259 }, { at: 2.9, x: 1486, y: 354 }],
      cues: [
        { at: 1.6, until: 3.1, box: [1416, 344, 149, 20], label: 'Remove from Wall', side: 'left' },
        { at: 5.8, box: [40, 70, 252, 20], label: 'Two files again', side: 'bottom' },
      ],
    },
    {
      title: 'Check the answer against the code',
      text: 'A link with line numbers scrolls the card to that place, so you can verify a claim in seconds.',
      dur: 9,
      clip: [29.8, 32.4],
      wait: 2.8,
      camera: [{ at: 0, to: [1130, 250, 750] }, { at: 3.8, to: [36, 110, 1440] }],
      taps: [{ at: 3.2, x: 1768, y: 461 }],
      cues: [
        { at: 1.1, until: 3.3, box: [1524, 452, 302, 35], label: 'popup.js, lines 766–775', side: 'left' },
        { at: 5, box: [59, 558, 1386, 339], label: 'The old listener the answer describes', side: 'top' },
      ],
    },
    {
      title: 'Look for what behaves differently',
      text: 'The answer also lists behavior differences. Check them in the code: a model can be wrong.',
      dur: 9,
      clip: [32.6, 36.4],
      camera: [{ at: 0, to: [1130, 130, 750] }],
      cues: [{ at: 4, box: [1486, 295, 364, 243], label: 'Worth a closer look', side: 'left' }],
    },
    {
      title: 'When to use it',
      dur: 9,
      card: `
        <h2 class="small" data-in="0">Take a move to the wall when</h2>
        <ul>
          <li data-in="0.6"><b>Moved code was also edited</b> and you want to know if it still does the same</li>
          <li data-in="1.6"><b>You did not write the change</b> and need the reason behind it</li>
          <li data-in="2.6"><b>A big diff hides a small story</b> and you want only the files that belong to it</li>
        </ul>
        <p data-in="4">Insight Workbench: Moves → Open on diffs wall → Chat</p>`,
    },
  ],
};
