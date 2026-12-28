// The places that a plugin runs in, all with the same four steps: start, command, restart and stop. Each says with
// `log()` all that its servers have logged so far.

import { execFile, execFileSync, spawn } from 'node:child_process';
import { createWriteStream } from 'node:fs';
import fs from 'node:fs/promises';
import path from 'node:path';
import { promisify } from 'node:util';

const run = promisify(execFile);
const LARGE = { maxBuffer: 256 << 20 };

export async function until(what, isSo, { timeout = 60_000, every = 100 } = {}) {
  const end = Date.now() + timeout;
  for (;;) {
    const answer = await isSo();
    if (answer) return answer;
    if (Date.now() > end) throw new Error(`waited ${timeout / 1000} s for ${what}`);
    await new Promise(resolve => setTimeout(resolve, every));
  }
}

/** What the recipe says, which is the only place that tells which server this is about. */
export async function recipeOf(project) {
  const text = await fs.readFile(path.join(project, 'propel.toml'), 'utf8');
  const [, version, build] = /^type = "paper@([^#"]+)#(\d+)"/m.exec(text);
  const table = text.split('[server.properties]')[1].split(/^\[/m)[0];
  const properties = {};
  for (const [, key, value] of table.matchAll(/^([\w.-]+) = "?([^"\n]*)"?$/gm)) properties[key] = value;
  const list = /^plugins = \[(.*)\]$/m.exec(text)[1];
  const plugins = [...list.matchAll(/"modrinth:([\w-]+)@([^"]+)"/g)].map(([, id, version]) => ({ id, version }));
  return { version, build, properties, plugins };
}

/** Paper as anybody runs it: its jar, a folder, and `stop` on the console. */
export class Plain {
  name = 'plain';
  port = 25_641;
  #lines = [];

  constructor(work, { recipe, jar }) {
    Object.assign(this, { directory: path.join(work, 'plain'), downloads: path.join(work, 'downloads'), recipe, jar });
  }

  async start() {
    await fs.rm(this.directory, { recursive: true, force: true });
    await fs.mkdir(path.join(this.directory, 'plugins'), { recursive: true });
    const jars = [this.jar, ...(await Promise.all(this.recipe.plugins.map(it => this.#plugin(it))))];
    for (const jar of jars) await fs.copyFile(jar, path.join(this.directory, 'plugins', path.basename(jar)));
    await fs.writeFile(path.join(this.directory, 'eula.txt'), 'eula=true\n');
    const properties = { ...this.recipe.properties, 'server-ip': '127.0.0.1', 'server-port': this.port };
    const text = Object.entries(properties).map(([key, value]) => `${key}=${value}\n`).join('');
    await fs.writeFile(path.join(this.directory, 'server.properties'), text);
    this.server = await this.#paper();
    await this.#launch();
  }

  async #paper() {
    const { version, build } = this.recipe;
    const about = `https://fill.papermc.io/v3/projects/paper/versions/${version}/builds/${build}`;
    return this.#download(`paper-${version}-${build}.jar`, about, it => it.downloads['server:default'].url);
  }

  async #plugin({ id, version }) {
    const about = `https://api.modrinth.com/v2/project/${id}/version/${version}`;
    return this.#download(`${id}-${version}.jar`, about, it => (it.files.find(file => file.primary) ?? it.files[0]).url);
  }

  /** The file [name], from where [urlIn] the answer of [about] says. */
  async #download(name, about, urlIn) {
    const file = path.join(this.downloads, name);
    if (await fs.stat(file).catch(() => null)) return file;
    const answer = await fetch(about);
    if (!answer.ok) throw new Error(`${about}: HTTP ${answer.status}`);
    const jar = await fetch(urlIn(await answer.json()));
    if (!jar.ok) throw new Error(`${jar.url}: HTTP ${jar.status}`);
    await fs.mkdir(this.downloads, { recursive: true });
    await fs.writeFile(`${file}.part`, Buffer.from(await jar.arrayBuffer()));
    await fs.rename(`${file}.part`, file);
    return file;
  }

  async #launch() {
    const from = this.#lines.length;
    this.process = spawn(java(), ['-Xmx1536M', '-jar', this.server, 'nogui'], { cwd: this.directory });
    this.exited = new Promise(resolve => this.process.once('exit', resolve));
    let rest = '';
    this.process.stdout.setEncoding('utf8').on('data', text => {
      const lines = (rest + text).split('\n');
      rest = lines.pop();
      this.#lines.push(...lines);
    });
    this.process.stderr.pipe(createWriteStream(path.join(this.directory, 'stderr.txt')));
    await until('the plain server', () => this.#lines.slice(from).some(line => line.includes('Done (')), { timeout: 180_000 });
  }

  async command(text) {
    this.process.stdin.write(`${text}\n`);
  }

  async restart() {
    await this.stop();
    await this.#launch();
  }

  async stop() {
    if (!this.process || this.process.exitCode !== null) return;
    this.process.stdin.write('stop\n');
    const late = setTimeout(() => this.process.kill('SIGKILL'), 60_000);
    await this.exited;
    clearTimeout(late);
  }

  log() {
    return this.#lines;
  }
}

/** 'propel dev', where a restart is the fresh server of a reload. */
export class Dev {
  name = 'dev';
  port = 25_642;

  constructor(work, { project, dev, mode }) {
    this.directory = path.join(work, mode === 'native' ? 'dev-native' : 'dev');
    if (mode === 'native') Object.assign(this, { name: 'dev-native', port: 25_643 });
    Object.assign(this, { project, dev, mode });
  }

  #propel(...args) {
    return run(this.dev, args, { cwd: this.directory, ...LARGE });
  }

  async start() {
    await fs.rm(this.directory, { recursive: true, force: true });
    const skip = new Set(['build', '.gradle', '.propel']);
    await fs.cp(this.project, this.directory, { recursive: true, filter: file => !skip.has(path.basename(file)) });
    const root = path.resolve(this.project, '../..');
    for (const file of ['gradlew', 'gradle/wrapper']) {
      await fs.cp(path.join(root, file), path.join(this.directory, file), { recursive: true });
    }
    await this.#propel('--detach', `--port=${this.port}`, `--mode=${this.mode}`, '--timeout=10m');
  }

  async command(text) {
    await this.#propel('exec', text);
  }

  async restart() {
    await this.#propel('reload');
  }

  async stop() {
    await this.#propel('stop').catch(() => {});
  }

  async log() {
    return (await this.#propel('logs')).stdout.split('\n');
  }
}

/** A box, where a restart is what comes closest: a server from the snapshot of the one before. */
export class Box {
  name = 'box';
  #before = [];
  #box = 'compare';
  #saved = 'propel-compare';

  constructor(work, { project, jar, box }) {
    Object.assign(this, { project, jar, box });
  }

  #propel(...args) {
    return run(this.box[0], [...this.box.slice(1), ...args], LARGE);
  }

  async #findPort() {
    const boxes = JSON.parse((await this.#propel('ls', '--json')).stdout);
    const found = JSON.stringify(boxes.boxes?.find(it => it.name === this.#box) ?? boxes);
    this.port = Number(/(?:127\.0\.0\.1|localhost):(\d+)/.exec(found)?.[1]);
    if (!this.port) throw new Error(`no address of the box in ${found}`);
  }

  async start() {
    await this.stop();
    await this.#propel('start', '--recipe', this.project, '--plugin', this.jar, '--name', this.#box);
    await this.#findPort();
  }

  async command(text) {
    await this.#propel('exec', this.#box, text);
  }

  async restart() {
    this.#before = await this.log();
    await this.#propel('snapshot', this.#box, '--name', this.#saved, '--stop', '--yes');
    await this.#propel('start', '--from', this.#saved, '--name', this.#box);
    await this.#findPort();
  }

  async stop() {
    await this.#propel('stop', this.#box).catch(() => {});
    await this.#propel('prune', this.#saved, '--yes').catch(() => {});
  }

  async log() {
    return [...this.#before, ...(await this.#propel('logs', this.#box)).stdout.split('\n')];
  }
}

let found;
function java() {
  if (process.env.COMPARE_JAVA) return process.env.COMPARE_JAVA;
  if (process.platform !== 'darwin') return 'java';
  found ??= execFileSync('/usr/libexec/java_home', ['-v', '25'], { encoding: 'utf8' }).trim();
  return path.join(found, 'bin/java');
}
