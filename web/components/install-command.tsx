"use client";

import { useEffect, useRef, useState, useSyncExternalStore } from "react";

const command = "npm install -g agent-minecraft";

// Clipboard support never changes, and the server can't copy anything.
const subscribe = () => () => {
  // Nothing to unsubscribe from.
};
const clipboardAvailable = () => Boolean(navigator.clipboard?.writeText);
const serverClipboard = () => false;

export default function InstallCommand() {
  const code = useRef<HTMLElement>(null);
  const clipboard = useSyncExternalStore(
    subscribe,
    clipboardAvailable,
    serverClipboard
  );
  const [blocked, setBlocked] = useState(false);
  const [message, setMessage] = useState("");
  const canCopy = clipboard && !blocked;

  useEffect(() => {
    if (!message) {
      return;
    }
    const timer = setTimeout(() => setMessage(""), 2400);
    return () => clearTimeout(timer);
  }, [message]);

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(command);
      setMessage("Copied");
    } catch {
      // Let the user copy the command manually if clipboard access is blocked.
      setBlocked(true);
      if (code.current) {
        window.getSelection()?.selectAllChildren(code.current);
      }
      setMessage("Copy the selected command");
    }
  };

  return (
    <div className="install">
      <code ref={code}>{command}</code>
      {canCopy && (
        <button
          type="button"
          onClick={copy}
          aria-label="Copy install command"
          title="Copy install command"
        >
          <svg
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            strokeWidth="1.7"
            strokeLinecap="round"
            strokeLinejoin="round"
            aria-hidden="true"
          >
            {message ? (
              <path d="m4 12 5 5L20 6" />
            ) : (
              <path d="M8 10q0-2 2-2h9q2 0 2 2v9q0 2-2 2h-9q-2 0-2-2zM4 15q-1 0-1-2V5q0-2 2-2h8q2 0 2 1" />
            )}
          </svg>
        </button>
      )}
      <output>{message}</output>
    </div>
  );
}
