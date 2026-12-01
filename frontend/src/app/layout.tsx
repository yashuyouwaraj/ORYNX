import type { Metadata } from "next";
import { Geist, Geist_Mono } from "next/font/google";

import AppProviders from "@/components/providers/AppProviders";
import "./globals.css";

const geistSans = Geist({
  variable: "--font-geist-sans",
  subsets: ["latin"],
});

const geistMono = Geist_Mono({
  variable: "--font-geist-mono",
  subsets: ["latin"],
});

export const metadata: Metadata = {
  title: "OrynX — Distributed Workflow Control Plane",
  description:
    "Distributed workflow orchestration, DAG execution monitoring, event timeline, and trace correlation.",
};

export default function RootLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  return (
    <html
      lang="en"
      className={`${geistSans.variable} ${geistMono.variable} dark h-full antialiased`}
    >
      <body className="min-h-full bg-[#111418] text-[#E6E8EB] antialiased">
        <AppProviders>{children}</AppProviders>
      </body>
    </html>
  );
}
