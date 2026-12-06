import { useRef, useState } from 'react';

/**
 * Link to Narrato Brain, the companion program that runs on the user's own PC
 * and turns a whole book into MP3 files with an offline voice (see brain/).
 *
 * The PC is the "brain" when it's on; this app is the fallback that reads on
 * the phone itself. Browsers block an https page (this app on GitHub Pages)
 * from calling a plain-http address on the home network, so for an http
 * address we open the PC's own page instead. An https address (for example
 * from `tailscale serve`) can take the upload straight from here.
 */
const ADDR_KEY = 'narrato.pcBrain.address';
const CODE_KEY = 'narrato.pcBrain.code';

function normalise(addr: string): string {
  let a = addr.trim().replace(/\/+$/, '');
  if (!a) return '';
  if (!/^https?:\/\//i.test(a)) a = `http://${a}`;
  if (/^http:\/\/[^/:]+$/i.test(a)) a += ':8765';
  return a;
}

export function PcBrainCard(): React.JSX.Element {
  const [address, setAddress] = useState(() => localStorage.getItem(ADDR_KEY) ?? '');
  const [code, setCode] = useState(() => localStorage.getItem(CODE_KEY) ?? '');
  const [editing, setEditing] = useState(() => !localStorage.getItem(ADDR_KEY));
  const [status, setStatus] = useState<string | null>(null);
  const fileInput = useRef<HTMLInputElement | null>(null);

  const save = () => {
    const a = normalise(address);
    setAddress(a);
    localStorage.setItem(ADDR_KEY, a);
    localStorage.setItem(CODE_KEY, code.trim().toUpperCase());
    setEditing(false);
  };

  const pageUrl = address ? `${address}/${code ? `?code=${encodeURIComponent(code)}` : ''}` : '';
  const canSendHere = address.startsWith('https://') || location.protocol === 'http:';

  const send = async (file: File) => {
    setStatus(`Sending ${file.name}…`);
    try {
      const res = await fetch(`${address}/api/books?filename=${encodeURIComponent(file.name)}`, {
        method: 'PUT',
        headers: { 'X-Access-Code': code },
        body: file,
      });
      const data = (await res.json().catch(() => ({}))) as { error?: string; title?: string };
      if (!res.ok) throw new Error(data.error ?? `Your PC said ${res.status}`);
      setStatus(`Sent "${data.title ?? file.name}". Your PC is turning it into MP3s.`);
    } catch (err) {
      setStatus(
        err instanceof Error && err.message.startsWith('Your PC')
          ? err.message
          : "Couldn't reach your PC. Is it on, with Narrato Brain running? You can still read it here on your phone."
      );
    }
  };

  return (
    <div className="card" style={{ margin: '14px 0' }}>
      <strong>{'\u{1F5A5}️'} Make an MP3 audiobook on your PC</strong>
      <p className="small muted" style={{ margin: '6px 0 10px' }}>
        Narrato Brain on your PC reads the whole book with its offline voice and saves MP3 chapters you can
        play anywhere. PC off? Just add the book below and it reads right here on your phone.
      </p>
      {editing ? (
        <div style={{ display: 'grid', gap: 8 }}>
          <input
            className="input"
            placeholder="PC address, e.g. 192.168.1.20:8765"
            value={address}
            onChange={(e) => setAddress(e.target.value)}
            inputMode="url"
          />
          <input
            className="input"
            placeholder="Access code (shown on the PC)"
            value={code}
            onChange={(e) => setCode(e.target.value)}
            autoCapitalize="characters"
          />
          <button className="btn btn-primary btn-sm" onClick={save} disabled={!address.trim()}>
            Save
          </button>
        </div>
      ) : (
        <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
          <a className="btn btn-primary btn-sm" href={pageUrl} target="_blank" rel="noreferrer">
            Open my PC library
          </a>
          {canSendHere ? (
            <>
              <button className="btn btn-sm" onClick={() => fileInput.current?.click()}>
                Send a book to my PC
              </button>
              <input
                ref={fileInput}
                type="file"
                hidden
                accept=".pdf,.epub,.txt,.md,.docx,.html,.htm"
                onChange={(e) => {
                  const f = e.target.files?.[0];
                  if (f) void send(f);
                  e.target.value = '';
                }}
              />
            </>
          ) : null}
          <button className="btn btn-ghost btn-sm" onClick={() => setEditing(true)}>
            Change
          </button>
        </div>
      )}
      {status ? (
        <p className="small" style={{ margin: '10px 0 0' }}>
          {status}
        </p>
      ) : null}
    </div>
  );
}
