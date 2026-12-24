// Scene script of the Context picker demo. Format: tools/demos/README.md.
// Clip times are seconds in the trimmed clip; boxes and camera rectangles are pixels of the 1920x1080 recording.
// The clip joins these seconds of two recordings of the same review, without the waiting in between:
// file_hierarchy_context_picker_diffs_wall.webm: 0.3-1.1, 18.6-28.5, 30.3-32, 34.6-38.8
// context_picker_atoms.webm: 0.6-5, 6.2-12.1, 15.8-27.1, 89.9-107
window.DEMO = {
  clip: ['clip.webm', 'clip.mp4'],
  steps: '#steps',
  scenes: [
    {
      title: 'Change the view, keep your place',
      dur: 5,
      card: `
        <h2 data-in="0">Change the view, keep your place</h2>
        <p data-in="0.7">How the context picker connects the views and tools of Insight Workbench.</p>`,
    },
    {
      title: 'The problem with many views',
      dur: 8,
      card: `
        <h2 class="small" data-in="0">You found the right code. Now you need another view of it.</h2>
        <div class="demo-pair">
          <div class="demo-file new" data-in="1">File hierarchy<b>src/chat, 10 files</b></div>
          <div class="demo-link" data-in="4.2"></div>
          <div class="demo-file new" data-in="1.8">Diffs wall<b>the same 10 files</b></div>
        </div>
        <p data-in="2.8">Usually you open the other tool and search for your place again.</p>
        <p data-in="4.6">The context picker takes the code with you.</p>`,
    },
    {
      title: 'One change, many views',
      text: 'Every tile shows the same 78 files in a different way. We start in File tree.',
      dur: 6,
      clip: [0, 0.7],
      camera: [{ at: 0, to: [0, 0, 1920] }],
      cues: [
        { at: 1, until: 3.6, box: [60, 152, 506, 23], label: 'What this review is about', side: 'bottom' },
        { at: 3.6, box: [579, 181, 244, 153], label: 'Folders and files', side: 'bottom' },
      ],
      taps: [{ at: 5.3, x: 735, y: 246 }],
    },
    {
      title: 'Right-click what you are looking at',
      text: 'Here it is the chat folder. Files, diffs, summaries and topics have Context… in their menu too.',
      dur: 8.5,
      clip: [0.8, 4.4],
      wait: 0.8,
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 2.6, to: [800, 130, 900] }],
      taps: [{ at: 1.7, x: 846, y: 288 }, { at: 7.8, x: 1078, y: 470 }],
      cues: [{ at: 4.8, box: [1040, 459, 148, 20], label: 'Opens the picker', side: 'left' }],
    },
    {
      title: 'See what you picked and what you can do',
      text: 'The picker shows the folder, a preview of its changes, and every action that works for it.',
      dur: 9,
      clip: [5.2, 6.4],
      camera: [{ at: 0, to: [800, 130, 900] }, { at: 0.3, to: [780, 505, 940] }],
      cues: [
        { at: 1.4, until: 3.8, box: [835, 566, 282, 23], label: 'Your context: 10 files', side: 'bottom' },
        { at: 3.8, until: 6.2, box: [1127, 562, 539, 268], label: 'Its code', side: 'left' },
        { at: 6.2, box: [835, 873, 831, 156], label: 'Where it can go', side: 'top' },
      ],
    },
    {
      title: 'Type to find an action',
      text: 'A few letters are enough. Choose Open on Diffs wall to read the changes side by side.',
      dur: 7,
      clip: [6.5, 9.4],
      wait: 0.4,
      camera: [{ at: 0, to: [780, 505, 940] }],
      cues: [{ at: 3.8, box: [835, 902, 145, 23], label: 'Take the folder to the wall', side: 'right' }],
      taps: [{ at: 6.3, x: 940, y: 914 }],
    },
    {
      title: 'The same 10 files, in a new view',
      text: 'The wall opens with the folder you picked, not with all 78 files. There is nothing to search for.',
      dur: 6.5,
      clip: [9.9, 10.7],
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 1.2, to: [36, 40, 960] }],
      cues: [{ at: 2.3, box: [40, 70, 160, 20], label: 'src/chat, 10 files', side: 'bottom' }],
    },
    {
      title: 'Work with it there',
      text: 'Cards puts the files next to each other. Summaries adds a short explanation above each diff.',
      dur: 7.5,
      clip: [10.8, 13.9],
      wait: 1,
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 4.4, to: [36, 60, 1200] }],
      taps: [{ at: 1.2, x: 357, y: 80 }, { at: 2.8, x: 664, y: 80 }],
      cues: [{ at: 5.4, box: [53, 133, 560, 46], label: 'What changed in this file', side: 'bottom' }],
    },
    {
      title: 'Go on from here',
      text: 'One file needs a closer look. Right-click a line in it to open the picker again.',
      dur: 8.5,
      clip: [15.1, 18.4],
      wait: 0.8,
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 3.8, to: [780, 40, 940] }],
      cues: [{ at: 5, box: [828, 106, 283, 268], label: 'Now there is more to pick', side: 'right' }],
    },
    {
      title: 'Choose how much to take',
      text: 'One line, one hunk, the file or the whole change. You can also take an AI summary instead of code.',
      dur: 10,
      clip: [19.6, 26.7],
      wait: 0.8,
      camera: [{ at: 0, to: [780, 40, 940] }],
      cues: [
        { at: 1.4, until: 2.7, box: [828, 125, 283, 23], label: 'One line', side: 'bottom' },
        { at: 3, until: 5.1, box: [828, 273, 283, 23], label: 'The whole file', side: 'right' },
        { at: 5.5, until: 6.9, box: [828, 347, 283, 23], label: 'The whole change, summarized', side: 'right' },
        { at: 7.2, box: [828, 324, 283, 23], label: 'This file’s diff, summarized', side: 'right' },
      ],
    },
    {
      title: 'Send it to any tool',
      text: 'Open the file in the editor, ask the chat, copy it for another agent, or continue in another view.',
      dur: 7.5,
      clip: [26.9, 33.9],
      camera: [{ at: 0, to: [780, 40, 940] }],
      cues: [{ at: 0.8, box: [828, 420, 831, 154], label: 'Actions for this file', side: 'top' }],
    },
    {
      title: 'Take one file to Atoms',
      text: 'Atoms explains a diff in small pieces. “This scope” opens it for the file you picked, not for the whole review.',
      dur: 8,
      clip: [34.3, 37.3],
      wait: 0.6,
      camera: [{ at: 0, to: [780, 40, 940] }],
      cues: [{ at: 3.8, box: [828, 469, 224, 23], label: 'Keeps your context', side: 'right' }],
      taps: [{ at: 7.2, x: 940, y: 481 }],
    },
    {
      title: 'The same file, piece by piece',
      text: 'The diff is now split into 6 atoms, sorted by topic. Point at a topic to see its lines.',
      dur: 10,
      clip: [38.4, 46.4],
      wait: 0.4,
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 6.6, to: [840, 40, 900] }],
      cues: [
        { at: 1.4, until: 3.6, box: [1050, 126, 730, 898], label: 'Topics', side: 'left' },
        { at: 7.6, box: [1018, 72, 416, 22], label: 'Still the file you picked', side: 'bottom' },
      ],
    },
    {
      title: 'Read the explanation next to the code',
      text: 'Select a topic to zoom in. The sentence says what changed, and the diff beside it lets you check that.',
      dur: 8.5,
      clip: [47.6, 53.8],
      camera: [{ at: 0, to: [0, 0, 1920] }, { at: 1.6, to: [36, 240, 1400] }],
      taps: [{ at: 0.2, x: 1168, y: 965 }],
      cues: [
        { at: 2.6, until: 5.6, box: [676, 400, 662, 46], label: 'What changed', side: 'bottom' },
        { at: 6, box: [50, 322, 595, 690], label: 'The lines it describes', side: 'right' },
      ],
    },
    {
      title: 'When to use it',
      dur: 9,
      card: `
        <h2 class="small" data-in="0">Open the context picker when</h2>
        <ul>
          <li data-in="0.6"><b>You found the right code</b> and want to see it in another view</li>
          <li data-in="1.6"><b>A review is too big</b> and you want to continue with one folder or file</li>
          <li data-in="2.6"><b>You have a question</b> and want the chat or another agent to see the same code</li>
        </ul>
        <p data-in="4">Insight Workbench: right-click → Context…</p>`,
    },
  ],
};
