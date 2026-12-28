// The differences that are there on purpose or can't be helped, each with the reason. All others are bugs. What is
// in here is in the README, too.

export const known = [
  {
    in: ['dev', 'dev-native'],
    what: /\.ops$/,
    why: 'Whoever joins a dev server becomes an operator.',
  },
  {
    in: ['dev-native', 'box'],
    what: /\.PropelWarmup\./,
    why: 'Before the snapshot, Propel logs in a test player once, so that the first real one does not wait.',
  },
  {
    in: ['dev-native'],
    what: /\.refusals$/,
    why: 'The old server goes on without ViaVersion until the next one is there. A normal one is not there at all.',
  },
  {
    in: ['dev'],
    what: /\.(load\.worlds|(enable|disable)\.(worlds|firstWorld))$/,
    why: 'The server runs already when the dev world comes into it, after an empty first world. Not so natively.',
  },
  {
    in: ['dev'],
    what: /\.look\.(score|team|bossBar)$/,
    why: 'A running server does not read these again, so they start over. Not so natively.',
  },
];
