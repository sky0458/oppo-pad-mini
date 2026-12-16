// SPDX-License-Identifier: GPL-3.0-or-later

use apple_hp::{
    admission::{EnrolledKey, Error},
    control::SessionChoice,
    negotiation::SupportedVideo,
    presentation::DecoderQueue,
    transport::{open_stock_control, CancelHandle, ControlRequest, SessionPrompt},
};
use std::{
    net::IpAddr,
    sync::{
        mpsc::{self, Receiver},
        Arc, Mutex, MutexGuard,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};
use zeroize::Zeroizing;

pub(crate) struct Request {
    pub(crate) endpoint: IpAddr,
    pub(crate) verified_pin: [u8; 32],
    pub(crate) account: Zeroizing<String>,
    pub(crate) password: Zeroizing<Vec<u8>>,
    pub(crate) codecs: SupportedVideo,
}

const CLIENT_LABEL: &str = "Pad Screen Sharing";
const SETUP_TIME: Duration = Duration::from_secs(45);

struct Ready {
    queue: DecoderQueue,
    expected: Option<(u16, u16)>,
}

#[derive(Default)]
struct State {
    ready: Option<Ready>,
    end: Option<Result<(), Error>>,
}

/// One explicitly started owner. Methods that wait or close network resources
/// are used by the Android control worker, not the main thread.
pub(crate) struct Connection {
    stop: CancelHandle,
    state: Arc<Mutex<State>>,
    incoming_choice: Receiver<SessionPrompt>,
    offered: Option<SessionPrompt>,
    worker: Option<JoinHandle<()>>,
}

impl Connection {
    pub(crate) fn start(request: Request) -> std::io::Result<Self> {
        let stop = CancelHandle::default();
        let state = Arc::new(Mutex::new(State::default()));
        let worker_stop = stop.clone();
        let worker_state = state.clone();
        let (choices, incoming_choice) = mpsc::sync_channel(1);
        let worker = thread::Builder::new()
            .name("apple-hp-connection".into())
            .spawn(move || {
                let action = || {
                    let Request {
                        endpoint,
                        verified_pin,
                        account,
                        password,
                        codecs,
                    } = request;
                    let enrolled = EnrolledKey::from_independently_verified_sha256(verified_pin);
                    let grant = open_stock_control(
                        ControlRequest {
                            endpoint,
                            enrolled_key: &enrolled,
                            username: &account,
                            password: &password,
                            client_label: CLIENT_LABEL,
                            setup_timeout: SETUP_TIME,
                        },
                        &worker_stop,
                        &choices,
                    )?;
                    drop(account);
                    drop(password);
                    let negotiated = grant.protect_initial_control()?.negotiate_video(codecs)?;
                    let expected = negotiated.answer().declared_size;
                    let live = negotiated.open_live_video()?;
                    lock(&worker_state).ready = Some(Ready {
                        queue: live.decoder_feed(),
                        expected,
                    });
                    live.run_to_decoder()
                };
                let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(action))
                    .unwrap_or(Err(Error::UnexpectedControl));
                worker_stop.cancel();
                let mut state = lock(&worker_state);
                state.ready = None;
                state.end = Some(result);
            })?;
        Ok(Self {
            stop,
            state,
            incoming_choice,
            offered: None,
            worker: Some(worker),
        })
    }

    pub(crate) fn decoder(&self) -> Option<(DecoderQueue, Option<(u16, u16)>)> {
        lock(&self.state)
            .ready
            .as_ref()
            .map(|ready| (ready.queue.clone(), ready.expected))
    }

    pub(crate) fn try_decoder(&self) -> Option<DecoderQueue> {
        self.state
            .try_lock()
            .ok()?
            .ready
            .as_ref()
            .map(|ready| ready.queue.clone())
    }

    pub(crate) fn choices(&mut self) -> u8 {
        if self.offered.is_none() {
            self.offered = self.incoming_choice.try_recv().ok();
        }
        if let Some(p) = &self.offered {
            if Instant::now() < p.deadline {
                return u8::from(p.offer.shared_console) | (u8::from(p.offer.own_session) << 1);
            }
        }
        self.offered = None;
        0
    }

    pub(crate) fn choose(&mut self, code: u8) -> bool {
        if !(1..=2).contains(&code) || self.choices() & code != code {
            return false;
        }
        let choice = if code == 1 {
            SessionChoice::SharedConsole
        } else {
            SessionChoice::OwnSession
        };
        self.offered
            .take()
            .is_some_and(|prompt| prompt.choose(choice))
    }

    pub(crate) fn cancel(&self) {
        self.stop.cancel();
    }

    pub(crate) fn ended(&self) -> Option<Result<(), Error>> {
        lock(&self.state).end
    }

    /// The registry only drops an already-ended connection. Joining here is
    /// off UI and proves the worker has left before the connection ID is freed.
    pub(crate) fn retire(mut self) {
        self.cancel();
        if let Some(worker) = self.worker.take() {
            let _ = worker.join();
        }
    }
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}
