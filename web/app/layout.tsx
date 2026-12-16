import type { Metadata, Viewport } from "next";
import type { ReactNode } from "react";

import "./globals.css";

export const metadata: Metadata = {
  title: "agent-minecraft — Minecraft CLI for coding agents",
  description:
    "Control Minecraft Java Edition clients from the command line. Render builds and assets as PNGs and validate resource packs without launching Minecraft.",
  icons: { icon: "/cube.svg" },
};

export const viewport: Viewport = { themeColor: "#faf9f2" };

export default function RootLayout({ children }: { children: ReactNode }) {
  return (
    <html lang="en">
      <body>{children}</body>
    </html>
  );
}
