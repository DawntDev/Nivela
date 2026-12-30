import { useEffect, useRef, useState, type KeyboardEvent } from 'react';
import type { WalkthroughVideo } from '../data/nav';
import { VideoWalkthrough } from './VideoWalkthrough';

interface Props {
  videos: WalkthroughVideo[];
  compact?: boolean;
}

/** Un video a la vez. Cada pestaña tiene su dirección (#id), para poder enlazarla. */
export function VideoTabs({ videos, compact }: Props) {
  const [active, setActive] = useState(videos[0].id);
  const root = useRef<HTMLDivElement | null>(null);
  const list = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    const open = (hash: string) => {
      const id = hash.slice(1);
      if (!videos.some((v) => v.id === id)) return;
      setActive(id);
      // El panel estaba oculto cuando el navegador intentó ir hasta él
      requestAnimationFrame(() => root.current?.scrollIntoView({ block: 'start' }));
    };
    const fromHash = () => open(location.hash);
    // La navegación sin recarga cambia el # sin avisar con «hashchange»
    const fromLink = (e: MouseEvent) => {
      const link = (e.target as Element).closest?.('a');
      if (link?.pathname === location.pathname) open(link.hash);
    };
    fromHash();
    window.addEventListener('hashchange', fromHash);
    document.addEventListener('click', fromLink);
    return () => {
      window.removeEventListener('hashchange', fromHash);
      document.removeEventListener('click', fromLink);
    };
  }, [videos]);

  useEffect(() => {
    root.current?.querySelectorAll('video').forEach((el) => {
      if (el.closest('[hidden]')) el.pause();
    });
    // En el teléfono la fila se desliza: la elegida debe quedar a la vista, sin mover la página
    const row = list.current;
    const tab = row?.querySelector<HTMLElement>('[aria-selected="true"]');
    if (row && tab) row.scrollTo({ left: tab.offsetLeft - (row.clientWidth - tab.offsetWidth) / 2 });
  }, [active]);

  const select = (id: string) => {
    setActive(id);
    history.replaceState(history.state, '', `#${id}`);
  };

  const onKey = (e: KeyboardEvent) => {
    const i = videos.findIndex((v) => v.id === active);
    const to = { ArrowRight: i + 1, ArrowLeft: i - 1, Home: 0, End: videos.length - 1 }[e.key];
    if (to === undefined) return;
    e.preventDefault();
    const next = videos[(to + videos.length) % videos.length].id;
    select(next);
    document.getElementById(`tab-${next}`)?.focus({ preventScroll: true });
  };

  return (
    <div ref={root} className="video-tabs">
      <div ref={list} role="tablist" aria-label="Videos" className="video-tablist" onKeyDown={onKey}>
        {videos.map((v) => (
          <button
            key={v.id}
            type="button"
            role="tab"
            id={`tab-${v.id}`}
            aria-selected={v.id === active}
            tabIndex={v.id === active ? 0 : -1}
            onClick={() => select(v.id)}
          >
            {v.tab}
          </button>
        ))}
      </div>
      {videos.map((v) => (
        <div key={v.id} role="tabpanel" aria-labelledby={`tab-${v.id}`} hidden={v.id !== active}>
          <VideoWalkthrough video={v} compact={compact} />
        </div>
      ))}
    </div>
  );
}
