import { ArrowCounterClockwise } from '@phosphor-icons/react/dist/csr/ArrowCounterClockwise';
import { ArrowsOut } from '@phosphor-icons/react/dist/csr/ArrowsOut';
import { Pause } from '@phosphor-icons/react/dist/csr/Pause';
import { Play } from '@phosphor-icons/react/dist/csr/Play';
import { motion, useReducedMotion } from 'motion/react';
import { useEffect, useRef, useState } from 'react';
import type { WalkthroughVideo } from '../data/nav';

interface Props {
  video: WalkthroughVideo;
  compact?: boolean;
  /** El video ya está dentro de su guía: no hace falta el enlace a ella. */
  inGuide?: boolean;
}

const clock = (seconds: number) => `${Math.floor(seconds / 60)}:${String(Math.floor(seconds % 60)).padStart(2, '0')}`;

export function VideoWalkthrough({ video, compact = false, inGuide = false }: Props) {
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const [playing, setPlaying] = useState(false);
  const [currentTime, setCurrentTime] = useState(0);
  const [duration, setDuration] = useState(0);
  const [loadError, setLoadError] = useState(false);
  const reduce = useReducedMotion();

  const activeChapter = (() => {
    let idx = 0;
    for (let i = 0; i < video.chapters.length; i++) {
      if (currentTime + 0.15 >= video.chapters[i].time) idx = i;
    }
    return idx;
  })();

  useEffect(() => {
    const el = videoRef.current;
    if (!el) return;
    const onTime = () => setCurrentTime(el.currentTime);
    const onMeta = () => setDuration(el.duration || 0);
    const onPlay = () => setPlaying(true);
    const onPause = () => setPlaying(false);
    el.addEventListener('timeupdate', onTime);
    el.addEventListener('loadedmetadata', onMeta);
    el.addEventListener('play', onPlay);
    el.addEventListener('pause', onPause);
    return () => {
      el.removeEventListener('timeupdate', onTime);
      el.removeEventListener('loadedmetadata', onMeta);
      el.removeEventListener('play', onPlay);
      el.removeEventListener('pause', onPause);
    };
  }, []);

  const playSafe = () => {
    const el = videoRef.current;
    if (!el) return;
    setLoadError(false);
    if (el.readyState === 0) el.load();
    el.play().catch(() => {
      el.load();
      el.play().catch(() => setLoadError(true));
    });
  };

  const togglePlay = () => {
    const el = videoRef.current;
    if (!el) return;
    if (el.paused) playSafe();
    else el.pause();
  };

  const jumpTo = (seconds: number) => {
    const el = videoRef.current;
    if (!el) return;
    const seekAndPlay = () => {
      try {
        el.currentTime = seconds;
      } catch {}
      playSafe();
    };
    if (el.readyState >= 1) {
      seekAndPlay();
    } else {
      el.addEventListener('loadedmetadata', seekAndPlay, { once: true });
      el.load();
    }
  };

  const replay = () => jumpTo(0);

  const fullscreen = () => {
    const el = videoRef.current;
    if (!el) return;
    el.requestFullscreen?.().catch(() => undefined);
  };

  const phone = video.aspect === 'phone';
  const total = duration || video.duration;
  const progressPct = Math.min(100, (currentTime / total) * 100);

  return (
    <motion.section
      id={video.id}
      initial={reduce ? false : { opacity: 0, y: 20 }}
      whileInView={{ opacity: 1, y: 0 }}
      viewport={{ once: true, amount: 0.15 }}
      transition={{ duration: 0.48, ease: [0.23, 1, 0.32, 1] }}
      className="panel overflow-hidden"
    >
      <div className={compact ? 'p-4 sm:p-6' : 'p-5 sm:p-7'}>
        <div className="mb-4 flex flex-wrap items-start justify-between gap-3">
          <div>
            <span
              className="inline-block rounded-full px-3 py-1 text-xs font-bold"
              style={{ backgroundColor: 'var(--accent-soft)', color: 'var(--accent)' }}
            >
              {video.badge}
            </span>
            <h2 className="font-display mt-2 text-2xl font-bold tracking-tight sm:text-3xl" style={{ margin: '0.5rem 0 0' }}>
              {video.title}
            </h2>
            <p className="mt-1.5 max-w-2xl text-[0.96875rem]" style={{ color: 'var(--muted)', margin: '0.4rem 0 0' }}>
              {video.summary}
            </p>
          </div>
          {!inGuide && (
            <a href={video.relatedHref} className="btn-quiet text-sm">
              {video.relatedLabel} →
            </a>
          )}
        </div>

        <div className={phone ? 'grid items-start gap-5 md:grid-cols-[minmax(0,300px)_minmax(0,1fr)]' : ''}>
        {/* Reproductor */}
        <div
          className={`overflow-hidden rounded-2xl border ${phone ? 'mx-auto w-full max-w-[300px]' : ''}`}
          style={{ backgroundColor: '#070c24', borderColor: 'var(--border)' }}
        >
          <div className="group relative">
            <video
              ref={videoRef}
              poster={video.poster}
              playsInline
              muted
              loop
              preload="none"
              onClick={togglePlay}
              onError={() => setLoadError(true)}
              onCanPlay={() => setLoadError(false)}
              className="block w-full cursor-pointer"
              style={{ aspectRatio: phone ? '9 / 20' : '16 / 10', objectFit: 'cover' }}
            >
              <source src={video.webm} type="video/webm" />
              <source src={video.mp4} type="video/mp4" />
            </video>

            {loadError && (
              <div className="absolute inset-x-4 top-4 rounded-2xl bg-[#0a1238]/90 px-4 py-2.5 text-xs font-semibold text-[#ffd37a]">
                No se pudo reproducir el video en este navegador.{' '}
                <a href={video.webm} className="underline">
                  Abrir WebM
                </a>{' '}
                ·{' '}
                <a href={video.mp4} className="underline">
                  Abrir MP4
                </a>
              </div>
            )}

            {!playing && (
              <button
                type="button"
                onClick={togglePlay}
                aria-label={`Reproducir ${video.title}`}
                className="absolute inset-0 flex items-center justify-center bg-[#0a1238]/35 transition-colors hover:bg-[#0a1238]/20"
              >
                <span
                  className="flex h-16 w-16 items-center justify-center rounded-full shadow-xl transition-transform group-hover:scale-105"
                  style={{ backgroundColor: '#1f3bff', color: '#ffffff' }}
                >
                  <Play size={28} weight="fill" className="translate-x-0.5" />
                </span>
              </button>
            )}
          </div>

          {/* Barra inferior de controles */}
          <div className="flex items-center gap-3 px-4 py-2.5 text-xs font-semibold text-[#e6f0ff]" style={{ backgroundColor: 'rgba(10, 18, 56, 0.9)' }}>
            <button
              type="button"
              onClick={togglePlay}
              aria-label={playing ? 'Pausar' : 'Reproducir'}
              className="flex h-8 w-8 items-center justify-center rounded-full bg-white/10 hover:bg-white/20"
            >
              {playing ? <Pause size={15} weight="fill" /> : <Play size={15} weight="fill" />}
            </button>
            <button
              type="button"
              onClick={replay}
              aria-label="Volver a empezar"
              className="flex h-8 w-8 items-center justify-center rounded-full bg-white/10 hover:bg-white/20"
            >
              <ArrowCounterClockwise size={15} weight="bold" />
            </button>

            <div className="relative h-2 flex-1 overflow-hidden rounded-full bg-white/15">
              <div
                className="h-full rounded-full transition-[width] duration-150"
                style={{ width: `${progressPct}%`, backgroundColor: '#7db8ff' }}
              />
            </div>

            <span className="tnum text-[#a9b9e6]">{clock(playing || currentTime > 0 ? currentTime : total)}</span>

            <button
              type="button"
              onClick={fullscreen}
              aria-label="Pantalla completa"
              className="flex h-8 w-8 items-center justify-center rounded-full bg-white/10 hover:bg-white/20"
            >
              <ArrowsOut size={15} weight="bold" />
            </button>
          </div>
        </div>

        {/* Capítulos sincronizados */}
        <div className={`grid grid-cols-1 gap-2.5 ${phone ? '' : 'mt-4 sm:grid-cols-2'}`}>
          {video.chapters.map((chapter, idx) => {
            const isCurrent = idx === activeChapter;
            return (
              <button
                key={chapter.label}
                type="button"
                onClick={() => jumpTo(chapter.time)}
                className="relative flex flex-col items-start gap-1 rounded-2xl border p-3.5 text-left transition-colors"
                style={{
                  backgroundColor: isCurrent ? 'var(--accent-soft)' : 'var(--canvas)',
                  borderColor: isCurrent ? 'var(--accent)' : 'var(--border)',
                }}
              >
                <div className="flex w-full items-center justify-between gap-2">
                  <span
                    className="flex h-6 w-6 items-center justify-center rounded-full text-xs font-bold"
                    style={{
                      backgroundColor: isCurrent ? 'var(--accent)' : 'var(--surface-subtle)',
                      color: isCurrent ? 'var(--on-accent)' : 'var(--ink)',
                    }}
                  >
                    {idx + 1}
                  </span>
                  <span className="tnum text-xs font-semibold" style={{ color: 'var(--muted)' }}>
                    {clock(chapter.time)}
                  </span>
                </div>
                <span className="font-display mt-1 text-base font-bold" style={{ color: 'var(--ink)' }}>
                  {chapter.label}
                </span>
                <span className="text-sm leading-relaxed" style={{ color: 'var(--muted)' }}>
                  {chapter.detail}
                </span>
              </button>
            );
          })}
        </div>
        </div>
      </div>
    </motion.section>
  );
}
