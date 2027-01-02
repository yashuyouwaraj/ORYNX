"use client";

import { useState } from "react";
import { Bell } from "lucide-react";
import { getStoredAuthToken } from "@/lib/auth/session";

const API_BASE_URL = process.env.NEXT_PUBLIC_API_BASE_URL ?? "http://localhost:8080";

interface NotificationItem {
  notificationId: string;
  severity: string;
  title: string;
  body: string;
  readAt: number | null;
}

export default function NotificationBell() {
  const [open, setOpen] = useState(false);
  const [items, setItems] = useState<NotificationItem[]>([]);

  const toggle = async () => {
    const next = !open;
    setOpen(next);
    if (!next) return;
    const token = getStoredAuthToken();
    try {
      const res = await fetch(`${API_BASE_URL}/api/v1/notifications`, {
        headers: token ? { Authorization: `Bearer ${token}` } : {},
      });
      if (res.ok) setItems((await res.json()) as NotificationItem[]);
    } catch {
      setItems([]);
    }
  };

  const unread = items.filter((i) => i.readAt === null).length;

  return (
    <div className="relative">
      <button
        type="button"
        onClick={() => void toggle()}
        aria-label="Open notifications"
        className="relative rounded-lg border border-zinc-800 bg-zinc-900/80 p-2 text-zinc-300 hover:text-white"
      >
        <Bell className="h-4 w-4" aria-hidden="true" />
        {unread > 0 && (
          <span className="absolute -top-1 -right-1 rounded-full bg-[#F59E3F] px-1 text-[10px] font-bold text-zinc-950">
            {unread}
          </span>
        )}
      </button>
      {open && (
        <div
          role="dialog"
          aria-label="Notifications"
          className="absolute right-0 mt-2 w-80 rounded-xl border border-zinc-800 bg-zinc-950 p-3 shadow-2xl z-50 space-y-2"
        >
          <div className="text-xs font-medium text-zinc-200 border-b border-zinc-800 pb-2">
            Notifications ({items.length})
          </div>
          {items.length === 0 ? (
            <p className="text-xs text-zinc-500 py-2">No notifications.</p>
          ) : (
            items.slice(0, 8).map((n) => (
              <div key={n.notificationId} className="rounded-lg border border-zinc-800/80 p-2 text-xs">
                <div className="font-medium text-zinc-100">{n.title}</div>
                <div className="text-[11px] text-zinc-400">{n.body}</div>
              </div>
            ))
          )}
        </div>
      )}
    </div>
  );
}
