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
];
