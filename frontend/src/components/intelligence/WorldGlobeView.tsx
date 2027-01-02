"use client";

import { useEffect, useRef, useState } from "react";
import * as THREE from "three";
import { Globe2, RefreshCw } from "lucide-react";
import { getStoredAuthToken } from "@/lib/auth/session";

interface WorldEvent {
  id: string;
  source: string;
  category: string;
  title: string;
  url: string;
  lat: number;
  lng: number;
  timestamp: number;
}

interface WorldIntelSnapshot {
  generatedAt: number;
  liveFetchEnabled: boolean;
  cached: boolean;
  sourceStatus: string[];
  events: WorldEvent[];
}

const API_BASE_URL = process.env.NEXT_PUBLIC_API_BASE_URL ?? "http://localhost:8080";

export default function WorldGlobeView() {
  const mountRef = useRef<HTMLDivElement | null>(null);
  const [snap, setSnap] = useState<WorldIntelSnapshot | null>(null);
  const [error, setError] = useState<string | null>(null);

  const load = async () => {
    setError(null);
    const token = getStoredAuthToken();
    try {
      const res = await fetch(`${API_BASE_URL}/api/v1/intelligence/world`, {
        headers: token ? { Authorization: `Bearer ${token}` } : {},
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      setSnap((await res.json()) as WorldIntelSnapshot);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to load world intelligence");
    }
  };

  useEffect(() => {
    let cancelled = false;
    void Promise.resolve().then(() => {
      if (!cancelled) void load();
    });
    return () => {
      cancelled = true;
    };
  }, []);

  useEffect(() => {
    const el = mountRef.current;
    if (!el) return;
    const width = el.clientWidth || 640;
    const height = 340;
    const scene = new THREE.Scene();
    const camera = new THREE.PerspectiveCamera(45, width / height, 0.1, 1000);
    camera.position.z = 5;
    let renderer: THREE.WebGLRenderer;
    try {
      renderer = new THREE.WebGLRenderer({ antialias: true, alpha: true });
    } catch {
      return;
    }
    renderer.setSize(width, height);
    el.innerHTML = "";
    el.appendChild(renderer.domElement);

    const globe = new THREE.Mesh(
      new THREE.SphereGeometry(1.6, 32, 24),
      new THREE.MeshBasicMaterial({ color: 0x0ea5e9, wireframe: true, transparent: true, opacity: 0.35 }),
    );
    scene.add(globe);

    (snap?.events ?? []).forEach((ev) => {
      const phi = ((90 - ev.lat) * Math.PI) / 180;
      const theta = ((ev.lng + 180) * Math.PI) / 180;
      const dot = new THREE.Mesh(
        new THREE.SphereGeometry(0.06, 8, 8),
        new THREE.MeshBasicMaterial({ color: 0xf59e3f }),
      );
      dot.position.set(
        -1.65 * Math.sin(phi) * Math.cos(theta),
        1.65 * Math.cos(phi),
        1.65 * Math.sin(phi) * Math.sin(theta),
      );
      globe.add(dot);
    });

    let rafId = 0;
    const animate = () => {
      rafId = requestAnimationFrame(animate);
      globe.rotation.y += 0.002;
      renderer.render(scene, camera);
    };
    animate();
    return () => {
      cancelAnimationFrame(rafId);
      renderer.dispose();
    };
  }, [snap]);

  return (
    <div className="min-h-screen bg-[#070E1B] text-zinc-100 p-6 space-y-6">
      <header className="flex items-center justify-between border-b border-zinc-800 pb-4">
        <div>
          <h1 className="text-xl font-semibold flex items-center gap-2">
            <Globe2 className="h-5 w-5 text-cyan-400" aria-hidden="true" />
            World Intelligence Globe
          </h1>
          <p className="text-xs text-zinc-400 mt-1">
            Public feed provenance with graceful fallback (no paid intelligence provider required).
          </p>
        </div>
        <button
          type="button"
          onClick={() => void load()}
          className="inline-flex items-center gap-1.5 rounded-lg border border-zinc-700 bg-zinc-900 px-3 py-1.5 text-xs hover:bg-zinc-800"
        >
          <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
          Refresh
        </button>
      </header>

      {error && (
        <div role="alert" className="rounded-lg border border-red-500/40 bg-red-950/40 p-3 text-xs text-red-200">
          {error}
        </div>
      )}

      <div ref={mountRef} className="w-full h-[340px] rounded-xl border border-zinc-800 bg-[#050a14]" />

      <section aria-label="Intelligence events" className="space-y-2">
        {(snap?.events ?? []).map((ev) => (
          <article key={ev.id} className="rounded-xl border border-zinc-800 bg-zinc-950/70 p-3 text-xs">
            <div className="flex items-center justify-between text-[11px] text-zinc-500 mb-1">
              <span className="font-mono text-cyan-300">{ev.source}</span>
              <span className="font-mono">{ev.category}</span>
            </div>
            <p className="text-zinc-100">{ev.title}</p>
          </article>
        ))}
      </section>
    </div>
  );
}
