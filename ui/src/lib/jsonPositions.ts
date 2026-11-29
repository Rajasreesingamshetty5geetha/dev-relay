export interface ParsedJson {
  value: unknown;
  lines: Map<string, number>;
}

export class JsonSyntaxError extends Error {
  readonly line: number;
  readonly column: number;
  constructor(message: string, line: number, column: number) {
    super(message);
    this.line = line;
    this.column = column;
  }
}

const ESCAPES: Record<string, string> = {
  '"': '"',
  '\\': '\\',
  '/': '/',
  b: '\b',
  f: '\f',
  n: '\n',
  r: '\r',
  t: '\t',
};

const LITERALS: [string, unknown][] = [
  ['true', true],
  ['false', false],
  ['null', null],
];

/** Strict JSON parser that records the 1-based line where every path starts. */
export function parseJsonWithLines(text: string): ParsedJson {
  let i = 0;
  let line = 1;
  let lineStart = 0;
  const lines = new Map<string, number>();

  const fail = (msg: string): never => {
    throw new JsonSyntaxError(msg, line, i - lineStart + 1);
  };

  const ws = () => {
    while (i < text.length) {
      const c = text[i];
      if (c === '\n') {
        line++;
        i++;
        lineStart = i;
      } else if (c === ' ' || c === '\t' || c === '\r') {
        i++;
      } else {
        break;
      }
    }
  };

  const describe = () => (i >= text.length ? 'end of input' : `'${text[i]}'`);

  const str = (): string => {
    i++;
    let out = '';
    for (;;) {
      if (i >= text.length) fail('Unterminated string');
      const c = text[i];
      if (c === '"') {
        i++;
        return out;
      }
      if (c === '\n') fail('Line break inside string');
      if (c === '\\') {
        const n = text[i + 1];
        if (n === 'u') {
          const hex = text.slice(i + 2, i + 6);
          if (!/^[0-9a-fA-F]{4}$/.test(hex)) fail('Bad unicode escape');
          out += String.fromCharCode(parseInt(hex, 16));
          i += 6;
        } else if (n !== undefined && n in ESCAPES) {
          out += ESCAPES[n];
          i += 2;
        } else {
          i++;
          fail('Bad escape sequence');
        }
      } else {
        out += c;
        i++;
      }
    }
  };

  const value = (path: string): unknown => {
    ws();
    lines.set(path, line);
    const c = text[i];
    if (c === '{') {
      i++;
      const obj: Record<string, unknown> = {};
      ws();
      if (text[i] === '}') {
        i++;
        return obj;
      }
      for (;;) {
        ws();
        if (text[i] !== '"') fail(`Expected property name but found ${describe()}`);
        const keyLine = line;
        const key = str();
        if (Object.prototype.hasOwnProperty.call(obj, key)) fail(`Duplicate key "${key}"`);
        ws();
        if (text[i] !== ':') fail(`Expected ':' but found ${describe()}`);
        i++;
        const childPath = path ? `${path}.${key}` : key;
        obj[key] = value(childPath);
        lines.set(childPath, keyLine);
        ws();
        if (text[i] === ',') {
          i++;
          ws();
          if (text[i] === '}') fail('Trailing comma');
          continue;
        }
        if (text[i] === '}') {
          i++;
          return obj;
        }
        fail(`Expected ',' or '}' but found ${describe()}`);
      }
    }
    if (c === '[') {
      i++;
      const arr: unknown[] = [];
      ws();
      if (text[i] === ']') {
        i++;
        return arr;
      }
      for (;;) {
        arr.push(value(`${path}[${arr.length}]`));
        ws();
        if (text[i] === ',') {
          i++;
          ws();
          if (text[i] === ']') fail('Trailing comma');
          continue;
        }
        if (text[i] === ']') {
          i++;
          return arr;
        }
        fail(`Expected ',' or ']' but found ${describe()}`);
      }
    }
    if (c === '"') return str();
    const m = /^-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?/.exec(text.slice(i, i + 64));
    if (m) {
      i += m[0].length;
      return Number(m[0]);
    }
    for (const [lit, v] of LITERALS) {
      if (text.startsWith(lit, i)) {
        i += lit.length;
        return v;
      }
    }
    return fail(`Unexpected ${describe()}`);
  };

  const result = value('');
  ws();
  if (i < text.length) fail(`Unexpected ${describe()} after the document`);
  return { value: result, lines };
}

/** Finds the editor line for a server-reported field such as "steps[1].url" or "/steps/1/url". */
export function lineForField(lines: Map<string, number>, field: string): number | undefined {
  let p = field.trim();
  if (p.startsWith('/')) {
    p = p
      .slice(1)
      .split('/')
      .map((seg) => (/^\d+$/.test(seg) ? `[${seg}]` : `.${seg}`))
      .join('')
      .replace(/^\./, '');
  }
  p = p
    .replace(/^\$\.?/, '')
    .replace(/^definition\.?/, '')
    .replace(/\.\[/g, '[')
    .replace(/\.(\d+)(?=\.|$)/g, '[$1]');
  while (p) {
    const hit = lines.get(p);
    if (hit !== undefined) return hit;
    const cut = Math.max(p.lastIndexOf('.'), p.lastIndexOf('['));
    if (cut <= 0) break;
    p = p.slice(0, cut);
  }
  return lines.get(p);
}

/** Pulls field paths like steps[2].retry.maxAttempts out of a free-text message. */
export function fieldsInMessage(message: string): string[] {
  const out = new Set<string>();
  const re = /\b((?:steps|trigger|name)(?:\[\d+\]|\.[A-Za-z0-9_-]+)*)/g;
  let m: RegExpExecArray | null;
  while ((m = re.exec(message))) out.add(m[1]);
  return [...out];
}
