import { forwardRef, useImperativeHandle, useMemo, useRef, type KeyboardEvent } from 'react';

export interface LineMark {
  line: number;
  kind: 'syntax' | 'server';
  message: string;
}

export interface JsonEditorHandle {
  jumpTo: (line: number) => void;
}

interface Props {
  value: string;
  onChange: (v: string) => void;
  marks?: LineMark[];
  rows?: number;
}

export const JsonEditor = forwardRef<JsonEditorHandle, Props>(function JsonEditor(
  { value, onChange, marks = [], rows = 28 },
  ref,
) {
  const taRef = useRef<HTMLTextAreaElement>(null);
  const gutterRef = useRef<HTMLDivElement>(null);
  const lineCount = useMemo(() => value.split('\n').length, [value]);

  const markByLine = useMemo(() => {
    const m = new Map<number, LineMark>();
    for (const mk of marks) {
      const prev = m.get(mk.line);
      if (!prev || mk.kind === 'syntax') m.set(mk.line, mk);
    }
    return m;
  }, [marks]);

  const jumpTo = (line: number) => {
    const ta = taRef.current;
    if (!ta) return;
    const lines = ta.value.split('\n');
    let pos = 0;
    for (let i = 0; i < line - 1 && i < lines.length; i++) pos += lines[i].length + 1;
    ta.focus();
    ta.setSelectionRange(pos, pos + (lines[line - 1]?.length ?? 0));
    const lh = parseFloat(getComputedStyle(ta).lineHeight) || 20;
    ta.scrollTop = Math.max(0, (line - 4) * lh);
  };

  useImperativeHandle(ref, () => ({ jumpTo }));

  const onKeyDown = (e: KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.key !== 'Tab') return;
    e.preventDefault();
    const ta = e.currentTarget;
    const { selectionStart: s, selectionEnd: end } = ta;
    onChange(value.slice(0, s) + '  ' + value.slice(end));
    requestAnimationFrame(() => {
      ta.selectionStart = ta.selectionEnd = s + 2;
    });
  };

  return (
    <div className="editor" style={{ height: `calc(${rows} * var(--editor-lh) + 24px)` }}>
      <div className="editor-gutter mono" ref={gutterRef} aria-hidden>
        {Array.from({ length: lineCount }, (_, i) => {
          const mk = markByLine.get(i + 1);
          return (
            <div
              key={i}
              className={`editor-ln${mk ? ` editor-ln-${mk.kind}` : ''}`}
              title={mk?.message}
              onClick={mk ? () => jumpTo(i + 1) : undefined}
            >
              {i + 1}
            </div>
          );
        })}
        <div className="editor-gutter-pad" />
      </div>
      <textarea
        ref={taRef}
        className="editor-text mono"
        value={value}
        spellCheck={false}
        wrap="off"
        autoCapitalize="off"
        autoCorrect="off"
        onChange={(e) => onChange(e.target.value)}
        onKeyDown={onKeyDown}
        onScroll={(e) => {
          if (gutterRef.current) gutterRef.current.scrollTop = e.currentTarget.scrollTop;
        }}
      />
    </div>
  );
});
