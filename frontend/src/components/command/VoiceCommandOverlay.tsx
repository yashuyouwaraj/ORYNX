"use client";

import { useState } from "react";
import { useRouter } from "next/navigation";
import { Mic, MicOff, Send } from "lucide-react";
import { getStoredAuthToken } from "@/lib/auth/session";

const API_BASE_URL = process.env.NEXT_PUBLIC_API_BASE_URL ?? "http://localhost:8080";
const ALLOWED_ROUTES = new Set([
  "/workspace", "/workflows", "/schedules", "/approvals", "/webhooks",
  "/forms", "/workers", "/designer", "/templates", "/integrations",
  "/capabilities", "/agents", "/memory", "/artifacts", "/marketplace",
  "/observability", "/analytics", "/intelligence",
]);

interface CommandDirective {
  type: string;
  target: string;
}

export default function VoiceCommandOverlay() {
  const router = useRouter();
  const [command, setCommand] = useState("");
  const [listening, setListening] = useState(false);
  const [status, setStatus] = useState<string | null>(null);
  const [pendingRoute, setPendingRoute] = useState<string | null>(null);

  const toggleVoice = () => {
    const win = window as unknown as {
      SpeechRecognition?: new () => {
        lang: string;
        onresult: (e: { results: ArrayLike<ArrayLike<{ transcript: string }>> }) => void;
        onend: () => void;
        onerror: () => void;
        start: () => void;
      };
      webkitSpeechRecognition?: new () => {
        lang: string;
        onresult: (e: { results: ArrayLike<ArrayLike<{ transcript: string }>> }) => void;
        onend: () => void;
        onerror: () => void;
        start: () => void;
      };
    };
    const Rec = win.SpeechRecognition ?? win.webkitSpeechRecognition;
    if (!Rec) {
      setStatus("Web Speech API unavailable in this browser; use text input.");
      return;
    }
    const rec = new Rec();
    rec.lang = "en-US";
    setListening(true);
    rec.onresult = (e) => setCommand(e.results[0]?.[0]?.transcript ?? "");
    rec.onerror = () => setStatus("Microphone permission denied or unavailable.");
    rec.onend = () => setListening(false);
    rec.start();
  };

  const submitCommand = async (source: "TEXT" | "VOICE") => {
    if (!command.trim()) return;
    setStatus("Interpreting...");
    setPendingRoute(null);
    const token = getStoredAuthToken();
    try {
      const res = await fetch(`${API_BASE_URL}/api/v1/ai/command`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          ...(token ? { Authorization: `Bearer ${token}` } : {}),
        },
        body: JSON.stringify({ command: command.trim(), source }),
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data = (await res.json()) as {
        summary: string;
        requiresConfirmation: boolean;
        directives: CommandDirective[];
      };
      setStatus(data.summary);
      const nav = data.directives.find((d) => d.type === "NAVIGATE" && ALLOWED_ROUTES.has(d.target));
      if (nav) {
        if (data.requiresConfirmation) {
          setPendingRoute(nav.target);
        } else {
          router.push(nav.target);
        }
      }
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Command failed");
    }
  };

  return (
    <div className="rounded-xl border border-zinc-800 bg-zinc-950/90 p-3 space-y-2">
      <div className="flex items-center gap-2">
        <button
          type="button"
          onClick={toggleVoice}
          aria-label={listening ? "Stop listening" : "Start voice command"}
          className={`rounded-lg border p-2 ${
            listening ? "border-amber-400 bg-amber-500/20 text-amber-200" : "border-zinc-700 bg-zinc-900 text-zinc-300"
          }`}
        >
          {listening ? <MicOff className="h-4 w-4" aria-hidden="true" /> : <Mic className="h-4 w-4" aria-hidden="true" />}
        </button>
        <input
          type="text"
          value={command}
          onChange={(e) => setCommand(e.target.value)}
          placeholder="Ask ORYNX (e.g. show world news, show failures)..."
          aria-label="ORYNX command input"
          className="flex-1 rounded-lg border border-zinc-700 bg-zinc-900 px-3 py-1.5 text-xs text-zinc-100 placeholder:text-zinc-500"
        />
        <button
          type="button"
          onClick={() => void submitCommand(listening ? "VOICE" : "TEXT")}
          aria-label="Send command"
          className="rounded-lg bg-cyan-500/90 hover:bg-cyan-400 px-3 py-1.5 text-xs font-medium text-zinc-950 inline-flex items-center gap-1"
        >
          <Send className="h-3.5 w-3.5" aria-hidden="true" />
          Run
        </button>
      </div>
      {status && <p className="text-[11px] text-zinc-400">{status}</p>}
      {pendingRoute && (
        <button
          type="button"
          onClick={() => router.push(pendingRoute)}
          className="rounded border border-amber-500/40 bg-amber-950/30 px-2.5 py-1 text-[11px] text-amber-200"
        >
          Confirm navigation to {pendingRoute}
        </button>
      )}
    </div>
  );
}
