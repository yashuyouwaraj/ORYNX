"use client";

import { useEffect, useRef } from "react";
import * as THREE from "three";

export interface GraphNode3D {
  id: string;
  label: string;
  status?: string;
}

export interface GraphEdge3D {
  source: string;
  target: string;
}

interface LiveOrchestration3DGraphProps {
  nodes: GraphNode3D[];
  edges: GraphEdge3D[];
  height?: number;
}

export default function LiveOrchestration3DGraph({
  nodes,
  edges,
  height = 380,
}: LiveOrchestration3DGraphProps) {
  const containerRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    const el = containerRef.current;
    if (!el) return;

    const width = el.clientWidth || 640;
    const scene = new THREE.Scene();
    const camera = new THREE.PerspectiveCamera(45, width / height, 0.1, 1000);
    camera.position.z = 14;

    let renderer: THREE.WebGLRenderer;
    try {
      renderer = new THREE.WebGLRenderer({ antialias: true, alpha: true });
    } catch {
      return;
    }
    renderer.setSize(width, height);
    renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
    el.innerHTML = "";
    el.appendChild(renderer.domElement);

    const positions = new Map<string, THREE.Vector3>();
    const group = new THREE.Group();
    const count = Math.max(1, nodes.length);
    const radius = Math.min(6, 2 + count * 0.4);

    nodes.forEach((n, idx) => {
      const angle = (idx / count) * Math.PI * 2;
      const y = ((idx % 3) - 1) * 1.4;
      const pos = new THREE.Vector3(Math.cos(angle) * radius, y, Math.sin(angle) * radius * 0.6);
      positions.set(n.id, pos);

      const color =
        n.status === "FAILED"
          ? 0xef4444
          : n.status === "RUNNING"
          ? 0xf59e3f
          : n.status === "COMPLETED"
          ? 0x10b981
          : 0x38bdf8;
      const geo = new THREE.SphereGeometry(0.35, 16, 16);
      const mat = new THREE.MeshBasicMaterial({ color });
      const mesh = new THREE.Mesh(geo, mat);
      mesh.position.copy(pos);
      group.add(mesh);
    });

    edges.forEach((e) => {
      const p1 = positions.get(e.source);
      const p2 = positions.get(e.target);
      if (!p1 || !p2) return;
      const geo = new THREE.BufferGeometry().setFromPoints([p1, p2]);
      const mat = new THREE.LineBasicMaterial({ color: 0x475569, transparent: true, opacity: 0.7 });
      group.add(new THREE.Line(geo, mat));
    });

    scene.add(group);

    let rafId = 0;
    const animate = () => {
      rafId = requestAnimationFrame(animate);
      group.rotation.y += 0.003;
      renderer.render(scene, camera);
    };
    animate();

    return () => {
      cancelAnimationFrame(rafId);
      renderer.dispose();
    };
  }, [nodes, edges, height]);

  return (
    <div
      ref={containerRef}
      style={{ height }}
      aria-label="Live 3D orchestration graph"
      className="w-full rounded-xl border border-zinc-800 bg-[#050a14] overflow-hidden"
    />
  );
}
