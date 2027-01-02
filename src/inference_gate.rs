//! Admission happens before taking an engine mutex. Waiting interactive final
//! decodes take precedence over the next subtitle/file/preparation window, and are
//! admitted among themselves in arrival order, so a later one cannot overtake one
//! already waiting.
use std::sync::{Condvar, Mutex};
#[derive(Default)]
struct State {
    busy: bool,
    waiting: usize,
    revoke_preview: Option<Box<dyn FnOnce() + Send>>,
    /// Ticket for the next interactive arrival.
    next_ticket: u64,
    /// Ticket of the next interactive admission; equal to `next_ticket` when none waits.
    serving: u64,
}
#[derive(Default)]
pub(crate) struct Gate {
    state: Mutex<State>,
    ready: Condvar,
}
pub(crate) struct Permit<'a>(&'a Gate);
impl Gate {
    pub(crate) fn acquire(&self, interactive: bool) -> Permit<'_> {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let ticket = interactive.then(|| {
            state.next_ticket += 1;
            state.next_ticket - 1
        });
        let blocked = |state: &State| {
            state.busy
                || match ticket {
                    Some(ticket) => state.serving != ticket,
                    None => state.serving != state.next_ticket,
                }
        };
        state.waiting += 1;
        if let Some(revoke) = state.revoke_preview.take() {
            revoke();
        }
        while blocked(&state) {
            state = self.ready.wait(state).unwrap_or_else(|p| p.into_inner());
        }
        state.waiting -= 1;
        if ticket.is_some() {
            state.serving += 1;
        }
        state.busy = true;
        Permit(self)
    }

    /// Optional preparation can try again on the next capture tick.
    pub(crate) fn try_background(&self) -> Option<Permit<'_>> {
        let mut state = self.state.try_lock().ok()?;
        if state.busy || state.waiting != 0 {
            return None;
        }
        state.busy = true;
        Some(Permit(self))
    }

    /// The native stream leases its weights until drop. Ordinary decodes
    /// revoke this permit so it only holds the lease while inference is idle.
    /// The callback only signals cancellation and must never wait for the worker.
    pub(crate) fn try_preview(&self, revoke: impl FnOnce() + Send + 'static) -> Option<Permit<'_>> {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if state.busy || state.waiting != 0 {
            return None;
        }
        state.busy = true;
        state.revoke_preview = Some(Box::new(revoke));
        Some(Permit(self))
    }
}
impl Drop for Permit<'_> {
    fn drop(&mut self) {
        let mut state = self.0.state.lock().unwrap_or_else(|p| p.into_inner());
        state.revoke_preview = None;
        state.busy = false;
        self.0.ready.notify_all();
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{mpsc, Arc};
    #[test]
    fn interactive_waiter_precedes_next_background_window() {
        let gate = Arc::new(Gate::default());
        let held = gate.acquire(false);
        let (tx, rx) = mpsc::channel();
        let g = gate.clone();
        let t = tx.clone();
        let interactive = std::thread::spawn(move || {
            let _permit = g.acquire(true);
            t.send("interactive").unwrap();
        });
        wait_for_tickets(&gate, 1);
        let g = gate.clone();
        let background = std::thread::spawn(move || {
            let _permit = g.acquire(false);
            tx.send("background").unwrap();
        });
        drop(held);
        assert_eq!(rx.recv().unwrap(), "interactive");
        assert_eq!(rx.recv().unwrap(), "background");
        interactive.join().unwrap();
        background.join().unwrap();
    }
    fn wait_for_tickets(gate: &Gate, issued: u64) {
        while gate.state.lock().unwrap().next_ticket < issued {
            std::thread::yield_now();
        }
    }
    #[test]
    fn interactive_waiters_are_admitted_in_arrival_order() {
        // A keyboard final decode already waiting goes before a caller tail that
        // arrives later, and both go before the next background window.
        let gate = Arc::new(Gate::default());
        let held = gate.acquire(false);
        let (tx, rx) = mpsc::channel();
        let spawn = |name: &'static str, interactive: bool| {
            let (g, t) = (gate.clone(), tx.clone());
            std::thread::spawn(move || {
                let _permit = g.acquire(interactive);
                t.send(name).unwrap();
            })
        };
        let keyboard = spawn("keyboard final", true);
        wait_for_tickets(&gate, 1);
        let caller = spawn("caller tail", true);
        wait_for_tickets(&gate, 2);
        let background = spawn("background window", false);
        drop(held);
        assert_eq!(rx.recv().unwrap(), "keyboard final");
        assert_eq!(rx.recv().unwrap(), "caller tail");
        assert_eq!(rx.recv().unwrap(), "background window");
        for thread in [keyboard, caller, background] {
            thread.join().unwrap();
        }
    }
    #[test]
    fn unwinding_releases_admission() {
        let gate = Gate::default();
        let _ = std::panic::catch_unwind(|| {
            let _permit = gate.acquire(false);
            panic!("injected");
        });
        let _permit = gate.acquire(true);
    }

    #[test]
    fn optional_background_work_does_not_revoke_a_preview_or_wait() {
        let gate = Gate::default();
        let preview = gate.try_preview(|| panic!("optional work must not cancel a preview")).unwrap();
        assert!(gate.try_background().is_none());
        drop(preview);
        assert!(gate.try_background().is_some());
    }

    #[test]
    fn ordinary_inference_cancels_the_preview_before_waiting_for_its_lease() {
        for interactive in [true, false] {
            let gate = Arc::new(Gate::default());
            let cancelled = Arc::new(AtomicBool::new(false));
            let revoked = cancelled.clone();
            let preview = gate
                .try_preview(move || revoked.store(true, Ordering::SeqCst))
                .unwrap();
            let other_gate = gate.clone();
            let decode = std::thread::spawn(move || {
                let _permit = other_gate.acquire(interactive);
            });
            while !cancelled.load(Ordering::SeqCst) {
                std::thread::yield_now();
            }
            assert!(gate.try_preview(|| {}).is_none());
            drop(preview);
            decode.join().unwrap();
            assert!(gate.try_preview(|| {}).is_some());
        }
    }
}
