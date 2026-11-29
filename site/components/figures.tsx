// The figures of the landing page: SVG drawn on the server and moved by CSS alone (globals.css, "Figures"). A moving
// figure steps through four states, the classes s0 to s3, four seconds each, shown one at a time; what does not change
// is drawn once. With reduced motion it shows one still frame, its second state (s1). The facts are the
// documentation's: the Avro engine's page (the upload window, segments, ranged reads) and the contract.

const CHAR = 7.8

/** A label drawn as a small card: plain, lit (open) or dashed (gone) */
function Chip({
  x,
  y,
  text,
  kind = 'plain',
}: {
  x: number
  y: number
  text: string
  kind?: 'plain' | 'open' | 'gone'
}): React.ReactElement {
  const box = { plain: 'fig-bar', open: 'fig-bar-on', gone: 'fig-bar fig-bar-gone' }[kind]
  return (
    <g>
      <rect className={box} x={x} y={y} width={text.length * CHAR + 16} height={24} rx={4} />
      <text className={kind === 'gone' ? 'fig-gone' : undefined} x={x + 8} y={y + 16}>
        {text}
      </text>
    </g>
  )
}

/** A party: a box with a name and what it calls */
function Stage({ x, y, w = 120, title, note }: { x: number; y: number; w?: number; title: string; note: string }): React.ReactElement {
  return (
    <g>
      <rect className="fig-card" x={x} y={y} width={w} height={54} rx={8} />
      <text className="fig-title" x={x + w / 2} y={y + 23} textAnchor="middle">
        {title}
      </text>
      <text className="fig-small" x={x + w / 2} y={y + 41} textAnchor="middle">
        {note}
      </text>
    </g>
  )
}

/** An arrow from x1 to x2 on one line, its dashes flowing; it points left when x2 is left of x1 */
function Flow({ x1, x2, y }: { x1: number; x2: number; y: number }): React.ReactElement {
  const dir = x2 > x1 ? 1 : -1
  return (
    <g>
      <line className="fig-link" x1={x1} y1={y} x2={x2 - 6 * dir} y2={y} />
      <path className="fig-arrow" d={`M${x2 - 10 * dir} ${y - 5}l${6 * dir} 5 ${-6 * dir} 5`} />
    </g>
  )
}

/** The blocks of a window: one per publish call, each written to the file before the call returns */
function Blocks({ x, y, count }: { x: number; y: number; count: number }): React.ReactElement {
  return (
    <g>
      {Array.from({ length: count }, (_, i) => (
        <rect key={i} className="fig-bar" x={x} y={y + i * 14} width={120} height={10} rx={2} />
      ))}
    </g>
  )
}

/**
 * The life of a message on a bucket, in four moments: publish calls are written to the open window on the local disk;
 * the window closes and is sealed; it is uploaded as the topic's next segment, created only if that number is free;
 * consumers read it in ranges.
 */
export function TopicFigure(): React.ReactElement {
  const captions = [
    '1  Publish: each call is written to the open window before it returns',
    '2  The window closes on size, on time or when its producer closes',
    '3  Uploaded as the next segment, created only if its number is free',
    '4  Visible: consumers read the segment in ranges, in order',
  ]
  return (
    <svg className="fig" viewBox="0 0 640 300" role="img" aria-labelledby="fig-topic-title fig-topic-desc">
      <title id="fig-topic-title">A topic on a bucket: from publish to read</title>
      <desc id="fig-topic-desc">
        A producer publishes messages; each call is written as a block to an upload window on the local disk before it
        returns. The window closes on size, on time, or when its producer closes, and is sealed. It is uploaded to the
        bucket as the topic's next segment, number 3 after segments 0 to 2, created only if that number is free. Then
        consumers read the segment in ranges, in order.
      </desc>
      <Stage x={20} y={40} title="Producer" note="publish(...)" />
      <Stage x={20} y={180} title="Consumer" note="receiveUpTo(...)" />
      <rect className="fig-embedded" x={160} y={20} width={170} height={150} rx={6} />
      <text className="fig-small" x={168} y={36}>
        local disk
      </text>
      <rect className="fig-card" x={350} y={20} width={270} height={230} rx={10} />
      <text className="fig-title" x={366} y={44}>
        bucket: topic orders
      </text>
      <Chip x={366} y={58} text="segment 0" />
      <Chip x={366} y={86} text="segment 1" />
      <Chip x={366} y={114} text="segment 2" />

      <g className="s0">
        <Flow x1={140} x2={176} y={67} />
        <rect className="fig-bar" x={176} y={48} width={138} height={110} rx={4} />
        <text className="fig-small" x={184} y={64}>
          window, open
        </text>
        <Blocks x={185} y={74} count={4} />
      </g>
      <g className="s1">
        <rect className="fig-bar-on" x={176} y={48} width={138} height={110} rx={4} />
        <text className="fig-small" x={184} y={64}>
          window, sealed
        </text>
        <Blocks x={185} y={74} count={6} />
      </g>
      <g className="s2">
        <rect className="fig-bar fig-bar-gone" x={176} y={48} width={138} height={110} rx={4} />
        <text className="fig-gone" x={184} y={64}>
          uploading
        </text>
        <Flow x1={314} x2={366} y={154} />
        <Chip x={366} y={142} text="segment 3, if free" kind="open" />
      </g>
      <g className="s3">
        <rect className="fig-bar" x={176} y={48} width={138} height={110} rx={4} />
        <text className="fig-small" x={184} y={64}>
          next window, open
        </text>
        <Chip x={366} y={142} text="segment 3" />
        <Flow x1={350} x2={140} y={207} />
        <text className="fig-told fig-answer" x={366} y={212}>
          read in ranges
        </text>
      </g>
      {captions.map((caption, stop) => (
        <text key={caption} className={`fig-told s${stop}`} x={320} y={282} textAnchor="middle">
          {caption}
        </text>
      ))}
    </svg>
  )
}

/**
 * The same 24 messages kept two ways: an object each, which costs a request each to write and to read, or one
 * segment, uploaded in one request and read in the ranges a consumer needs.
 */
export function WindowFigure(): React.ReactElement {
  const cells = Array.from({ length: 24 }, (_, i) => ({ x: 36 + (i % 6) * 44, y: 62 + Math.floor(i / 6) * 34 }))
  return (
    <svg className="fig" viewBox="0 0 640 260" role="img" aria-labelledby="fig-window-title fig-window-desc">
      <title id="fig-window-title">An object per message, or one segment per window</title>
      <desc id="fig-window-desc">
        On the left, 24 messages kept as 24 objects: a request each to write them, and a request each to read them. On
        the right, the same 24 messages as blocks of one segment: one request uploads it, and a consumer reads only the
        ranges it needs.
      </desc>
      <rect className="fig-card" x={20} y={10} width={290} height={210} rx={10} />
      <text className="fig-title" x={36} y={36}>
        An object per message
      </text>
      {cells.map((cell) => (
        <rect key={`${cell.x}-${cell.y}`} className="fig-bar" x={cell.x} y={cell.y} width={36} height={26} rx={3} />
      ))}
      <text className="fig-told fig-missing" x={36} y={206}>
        24 requests to write, 24 to read
      </text>

      <rect className="fig-card" x={330} y={10} width={290} height={210} rx={10} />
      <text className="fig-title" x={346} y={36}>
        One segment per window
      </text>
      <rect className="fig-bar-on" x={346} y={50} width={258} height={136} rx={6} />
      {Array.from({ length: 24 }, (_, i) => (
        <rect key={i} className="fig-bar" x={356} y={58 + i * 5} width={238} height={3} rx={1} />
      ))}
      <text className="fig-told fig-answer" x={346} y={206}>
        1 request to write; reads take ranges
      </text>
      <text className="fig-small" x={320} y={248} textAnchor="middle">
        On a bucket, a window holds up to 64 MiB or a minute of messages, both configurable.
      </text>
    </svg>
  )
}
