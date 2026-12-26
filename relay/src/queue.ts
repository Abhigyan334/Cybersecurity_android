// D70 B: per-device offline command queue.
//
// A command POST for a device with no channel is queued (202 queued with a command id);
// the queue is per-device and ordered, flushed on reconnect. Status transitions
// queued -> delivered -> result. A queued command that outlives the TTL becomes
// `expired` and is removed. This module is pure (no I/O) so it is unit-tested directly.
import type { Json } from "./jcs";

export type QueueStatus = "queued" | "delivered" | "expired";

export interface QueuedCommand {
  command_id: string;
  device_id: string;
  campaign_id: string;
  command: string;
  wire_family: string;
  params: { [key: string]: Json };
  options_hash: string;
  seat_id: string;
  operator_id: string;
  session_id: string;
  enqueued_at: number;
  expires_at: number;
  status: QueueStatus;
  delivered_at: number | null;
}

export type QueueInput = Omit<QueuedCommand, "enqueued_at" | "expires_at" | "status" | "delivered_at">;

export class CommandQueue {
  private readonly byDevice = new Map<string, QueuedCommand[]>();

  constructor(readonly ttlMs: number) {
    if (!Number.isFinite(ttlMs) || ttlMs <= 0) throw new Error("queue TTL must be a positive number of ms");
  }

  /** Appends one command at the end of the device queue (FIFO). */
  enqueue(input: QueueInput, nowMs: number): QueuedCommand {
    const entry: QueuedCommand = {
      ...input,
      enqueued_at: nowMs,
      expires_at: nowMs + this.ttlMs,
      status: "queued",
      delivered_at: null,
    };
    const list = this.byDevice.get(input.device_id) ?? [];
    list.push(entry);
    this.byDevice.set(input.device_id, list);
    return entry;
  }

  list(deviceId: string): QueuedCommand[] {
    return [...(this.byDevice.get(deviceId) ?? [])];
  }

  pendingCount(deviceId: string): number {
    return (this.byDevice.get(deviceId) ?? []).length;
  }

  /** 1-based position in the device queue, or 0 when the command is not queued. */
  position(deviceId: string, commandId: string): number {
    const idx = (this.byDevice.get(deviceId) ?? []).findIndex((e) => e.command_id === commandId);
    return idx < 0 ? 0 : idx + 1;
  }

  /** Removes expired entries from every queue (in order) and returns them. */
  expireDue(nowMs: number): QueuedCommand[] {
    const out: QueuedCommand[] = [];
    for (const deviceId of Array.from(this.byDevice.keys())) {
      const list = this.byDevice.get(deviceId);
      if (!list) continue;
      const remaining: QueuedCommand[] = [];
      for (const entry of list) {
        if (nowMs >= entry.expires_at) {
          entry.status = "expired";
          out.push(entry);
        } else {
          remaining.push(entry);
        }
      }
      if (remaining.length > 0) this.byDevice.set(deviceId, remaining);
      else this.byDevice.delete(deviceId);
    }
    return out;
  }

  /**
   * Looks at the head of one device queue: expired entries are removed, and the next live
   * entry (still queued, not delivered yet) is returned without removing it.
   */
  peek(deviceId: string, nowMs: number): { entry: QueuedCommand | null; expired: QueuedCommand[] } {
    const list = this.byDevice.get(deviceId) ?? [];
    const expired: QueuedCommand[] = [];
    const remaining: QueuedCommand[] = [];
    for (const entry of list) {
      if (nowMs >= entry.expires_at) {
        entry.status = "expired";
        expired.push(entry);
      } else {
        remaining.push(entry);
      }
    }
    if (remaining.length > 0) this.byDevice.set(deviceId, remaining);
    else this.byDevice.delete(deviceId);
    return { entry: remaining.length > 0 ? remaining[0] : null, expired };
  }

  /** Removes one entry (delivered or already expired) from the device queue. */
  take(deviceId: string, commandId: string): QueuedCommand | null {
    const list = this.byDevice.get(deviceId) ?? [];
    const idx = list.findIndex((e) => e.command_id === commandId);
    if (idx < 0) return null;
    const [entry] = list.splice(idx, 1);
    if (list.length === 0) this.byDevice.delete(deviceId);
    else this.byDevice.set(deviceId, list);
    return entry;
  }
}
