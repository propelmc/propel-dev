// Runs the witness plugin through the same steps in a plain Paper server, in 'propel dev' and in a box, and lists
// where a plugin or a player would notice a difference. Exits with 1 if there is one that isn't in known.mjs.
//
//   node compare.mjs                  the plain server, dev and a box
//   node compare.mjs dev dev-native   only these, beside the plain server
//   node compare.mjs --all            prints everything that was seen, not only what differs
//
// PROPEL_DEV and PROPEL_BOX name other builds of the two tools ("propel dev" and "propel box" otherwise).

import { execFileSync } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import mineflayer from 'mineflayer';
import { Box, Dev, Plain, recipeOf, until } from './hosts.mjs';
import { known } from './known.mjs';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const WORK = path.join(HERE, 'build');
const PROJECT = path.join(HERE, 'witness');
const PLAYERS = ['Alice_rides', 'Bob_carries', 'Carol_crafts', 'Dave_sleeps', 'Erin_boats', 'Gina_shares', 'Hugo_joins'];
// Has an older Minecraft, which takes ViaVersion, and never leaves: they're back as soon as the next server lets them.
const STAYS = 'Frank_stays';
const JAR = path.join(PROJECT, 'build/libs/witness-1.jar');

const words = process.argv.slice(2);
const all = words.includes('--all');
const named = words.filter(word => word !== '--all');
const recipe = await recipeOf(PROJECT);
const dev = process.env.PROPEL_DEV ?? path.join(HERE, '../propel-dev');
const box = process.env.PROPEL_BOX ? [process.env.PROPEL_BOX] : ['propel', 'box'];
const HOSTS = {
  dev: () => new Dev(WORK, { project: PROJECT, dev, mode: 'auto' }),
  'dev-native': () => new Dev(WORK, { project: PROJECT, dev, mode: 'native' }),
  box: () => new Box(WORK, { project: PROJECT, jar: JAR, box }),
};
const unknown = named.filter(name => !HOSTS[name]);
if (unknown.length) {
  console.error(`No ${unknown.join(', ')}. There are: ${Object.keys(HOSTS).join(', ')}, --all`);
  process.exit(2);
}

function join(port, name, version = '26.1') {
  return new Promise((resolve, reject) => {
    const bot = mineflayer.createBot({ host: '127.0.0.1', port, username: name, auth: 'offline', version, physicsEnabled: false, hideErrors: true });
    const late = setTimeout(() => (bot.end(), reject(new Error(`${name} did not get in within 30 s`))), 30_000);
    const fail = error => (clearTimeout(late), reject(error));
    bot.once('spawn', () => (clearTimeout(late), resolve(bot)));
    bot.on('kicked', why => fail(new Error(`${name} was kicked: ${JSON.stringify(why)}`)));
    bot.on('error', fail);
    bot.on('end', () => fail(Object.assign(new Error(`${name} lost the connection`), { code: 'ENDED' })));
  });
}

/**
 * [STAYS] joins, or joins again once [last] is over. What a server says that turns them away gets
 * into [refusals]; errors with a code are those of a connection that nobody answers.
 */
async function stay(host, refusals, last) {
  if (last) {
    await new Promise(resolve => (last.once('end', resolve), last._client.once('transfer', () => last.end())));
  }
  const end = Date.now() + 180_000;
  for (;;) {
    try {
      return await join(host.port, STAYS, '1.21.11');
    } catch (e) {
      if (!e.code) refusals.push(e.message);
      if (Date.now() > end) throw e;
      await pause(0.1);
    }
  }
}

const pause = seconds => new Promise(resolve => setTimeout(resolve, seconds * 1000));

/** All that the plugin says in [host], before a restart and after it, by what it is about. */
async function witness(host) {
  const step = async command => {
    await host.command(`witness ${command}`);
    const done = `WITNESS done with ${command}`;
    await until(`"${done}" in ${host.name}`, async () => (await host.log()).some(line => line.includes(done)));
  };
  let bots = [];
  let stays;
  const refusals = [];
  const everybodyJoins = async () => {
    for (const name of PLAYERS) bots.push(await join(host.port, name));
    await pause(1);
  };
  try {
    await host.start();
    await step('prepare');
    await everybodyJoins();
    stays = await stay(host, refusals);
    await step('players');
    await pause(1);
    await step('task');
    const back = stay(host, refusals, stays);
    await Promise.all([host.restart(), back]);
    stays = await back;
    bots.forEach(bot => bot.end());
    bots = [];
    await pause(1);
    await everybodyJoins();
    await step('look');
    return facts(await host.log()).set(`again.${STAYS}.refusals`, refusals.join(' | ') || 'none');
  } finally {
    stays?.end();
    bots.forEach(bot => bot.end());
    await host.stop();
  }
}

/**
 * The notes of two runs of the plugin: the one that everything was put into, and the one that it was looked for in.
 * Propel starts a server once or twice more than that, for its snapshot.
 */
function facts(lines) {
  const runs = [];
  for (const line of lines) {
    const [, what, value] = /WITNESS (\S.*?) = (.*?)\s*$/.exec(line) ?? [];
    if (!what) continue;
    if (what === 'load.worlds') runs.push(new Map());
    const run = runs.at(-1);
    run.set(what, run.has(what) ? `${run.get(what)} | ${value}` : value);
  }
  const [first, again] = ['prepared', 'looked'].map(what => runs.find(run => run.has(what)));
  if (!first || !again || first === again) throw new Error(`these are not two runs: ${lines.join('\n')}`);
  return new Map([...[...first].map(([key, value]) => [`first.${key}`, value]), ...[...again].map(([key, value]) => [`again.${key}`, value])]);
}

function report(plain, name, other) {
  let news = 0;
  const keys = [...new Set([...plain.keys(), ...other.keys()])];
  console.log(`\n${name}: ${keys.length} things compared`);
  for (const key of keys) {
    const [expected, found] = [plain.get(key) ?? '(nothing)', other.get(key) ?? '(nothing)'];
    if (expected === found) continue;
    const why = known.find(it => it.in.includes(name) && it.what.test(key))?.why;
    if (!why) news++;
    console.log(`  ${why ? 'known' : 'DIFFERS'}  ${key}\n           plain: ${expected}\n           ${name}: ${found}${why ? `\n           ${why}` : ''}`);
  }
  return news;
}

execFileSync(path.join(HERE, '../gradlew'), ['-p', PROJECT, 'jar', '--console=plain', '-q'], { stdio: 'inherit' });
const plain = await witness(new Plain(WORK, { recipe, jar: JAR }));
if (all) for (const [key, value] of plain) console.log(`${key} = ${value}`);
let news = 0;
for (const name of named.length ? named : ['dev', 'box']) news += report(plain, name, await witness(HOSTS[name]()));
console.log(news ? `\n${news} differences that nobody knows of` : '\nNo difference that isn\'t known');
process.exit(news ? 1 : 0);
