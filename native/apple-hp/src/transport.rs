// SPDX-License-Identifier: GPL-3.0-or-later

use crate::{
    admission::{verify_advertised_key, EnrolledKey, Error},
    control::{ControlGranted, SessionChoice, SessionOffer},
};
use std::{
    io::{self, Read, Write},
    net::{IpAddr, Shutdown, SocketAddr, TcpStream},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex, MutexGuard,
    },
    time::{Duration, Instant},
};

const SCREEN_SHARING_PORT: u16 = 5900;
const MAX_SETUP: Duration = Duration::from_secs(45);
const MAX_CONNECT: Duration = Duration::from_secs(5);

#[derive(Clone, Default)]
pub struct CancelHandle(Arc<Attempt>);

#[derive(Default)]
struct Attempt {
    started: AtomicBool,
    stopped: AtomicBool,
    interrupt_socket: Mutex<Option<TcpStream>>,
}

impl CancelHandle {
    /// Interrupt active reads/writes; a connect not yet completed has its own
    /// bounded timeout. This handle is not reused across connection attempts.
    pub fn cancel(&self) {
        self.0.stopped.store(true, Ordering::Release);
        let socket = self.slot().take();
        if let Some(socket) = socket {
            let _ = socket.shutdown(Shutdown::Both);
        }
    }

    fn cancelled(&self) -> bool {
        self.0.stopped.load(Ordering::Acquire)
    }

    fn slot(&self) -> MutexGuard<'_, Option<TcpStream>> {
        self.0
            .interrupt_socket
            .lock()
            .unwrap_or_else(|e| e.into_inner())
    }
}

pub struct ControlRequest<'a> {
    /// An address the user already chose. No DNS, range probing, or retries.
    pub endpoint: IpAddr,
    pub enrolled_key: &'a EnrolledKey,
    pub username: &'a str,
    pub password: &'a [u8],
    pub client_label: &'a str,
    pub setup_timeout: Duration,
}

/// This intentionally runs on a connection worker, not Android's UI thread.
/// The chooser must respect the absolute deadline or return promptly on
/// cancellation. The returned state is pre-media and cannot yet send input.
pub fn open_stock_control(
    request: ControlRequest<'_>,
    stop: &CancelHandle,
    choose: impl FnOnce(SessionOffer, Instant) -> Option<SessionChoice>,
) -> Result<ControlGranted<OwnedTcp>, Error> {
    if !allowed(request.endpoint) {
        return Err(Error::EndpointNotAllowed);
    }
    let budget = request.setup_timeout.min(MAX_SETUP);
    if budget.is_zero() {
        return Err(Error::Deadline);
    }
    let deadline = Instant::now() + budget;
    let stopped = || stop.cancelled() || Instant::now() >= deadline;
    let attempt = || {
        let address = SocketAddr::new(request.endpoint, SCREEN_SHARING_PORT);
        if stop.0.started.swap(true, Ordering::AcqRel) {
            return Err(Error::AlreadyStarted);
        }
        if stopped() {
            return Err(Error::Cancelled);
        }
        let sock = TcpStream::connect_timeout(&address, budget.min(MAX_CONNECT))?;
        let tcp = OwnedTcp::install(sock, stop.clone(), deadline)?;
        let pinned = verify_advertised_key(tcp, request.enrolled_key)?;
        let auth = pinned.authenticate_account(request.username, request.password, stopped)?;
        let grant = auth.initialize_control(
            request.client_label,
            |offered| choose(offered, deadline),
            stopped,
        )?;
        if stopped() {
            return Err(Error::Cancelled);
        }
        Ok(grant)
    };
    let control = attempt();
    match control {
        Err(Error::Cancelled | Error::Transport(_)) if stop.cancelled() => Err(Error::Cancelled),
        Err(Error::Cancelled | Error::Transport(_)) if Instant::now() >= deadline => {
            Err(Error::Deadline)
        }
        other => other,
    }
}

/// Owns the connection while the setup deadline is active. The only clone is
/// private and exists so cancelling can use shutdown to interrupt the owner.
pub struct OwnedTcp {
    socket: TcpStream,
    stop: CancelHandle,
    deadline: Instant,
}

impl OwnedTcp {
    fn install(socket: TcpStream, stop: CancelHandle, deadline: Instant) -> Result<Self, Error> {
        socket.set_nodelay(true)?;
        {
            let mut slot = stop.slot();
            if stop.cancelled() {
                return Err(Error::Cancelled);
            }
            *slot = Some(socket.try_clone()?);
        }
        Ok(Self {
            socket,
            stop,
            deadline,
        })
    }

    fn before_io(&self) -> io::Result<Duration> {
        if self.stop.cancelled() {
            return Err(io::ErrorKind::ConnectionAborted.into());
        }
        self.deadline
            .checked_duration_since(Instant::now())
            .filter(|d| !d.is_zero())
            .ok_or_else(|| io::ErrorKind::TimedOut.into())
    }
}

impl Read for OwnedTcp {
    fn read(&mut self, data: &mut [u8]) -> io::Result<usize> {
        self.socket.set_read_timeout(Some(self.before_io()?))?;
        self.socket.read(data)
    }
}

impl Write for OwnedTcp {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        self.socket.set_write_timeout(Some(self.before_io()?))?;
        self.socket.write(data)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.before_io()?;
        self.socket.flush()
    }
}

impl Drop for OwnedTcp {
    fn drop(&mut self) {
        let _ = self.socket.shutdown(Shutdown::Both);
        let _ = self.stop.slot().take();
    }
}

fn allowed(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(ip) => {
            let [a, b, ..] = ip.octets();
            ip.is_private() || (a == 100 && (64..=127).contains(&b))
        }
        IpAddr::V6(ip) => ip.is_unique_local(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{net::TcpListener, sync::mpsc, thread};

    fn local() -> (TcpStream, TcpStream) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let our = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (peer, _) = listener.accept().unwrap();
        (our, peer)
    }

    #[test]
    fn active_cancel_interrupts_the_actual_owned_socket() {
        let (our, mut server) = local();
        let stop = CancelHandle::default();
        let mut transport =
            OwnedTcp::install(our, stop.clone(), Instant::now() + Duration::from_secs(5)).unwrap();
        let (tx, rx) = mpsc::channel();
        let t = thread::spawn(move || {
            let _ = tx.send(transport.read(&mut [0_u8; 1]));
        });
        stop.cancel();
        let terminal = rx.recv_timeout(Duration::from_secs(1)).unwrap();
        assert!(matches!(terminal, Ok(0)) || terminal.is_err());
        t.join().unwrap();
        assert!(stop.slot().is_none());
        server
            .set_read_timeout(Some(Duration::from_secs(1)))
            .unwrap();
        assert_eq!(server.read(&mut [0_u8; 1]).unwrap(), 0);
    }

    #[test]
    fn setup_does_not_reset_deadline_on_partial_input() {
        let (our, mut server) = local();
        let stop = CancelHandle::default();
        let deadline = Instant::now() + Duration::from_millis(150);
        let mut transport = OwnedTcp::install(our, stop, deadline).unwrap();
        server.write_all(&[3]).unwrap();
        let trickle = thread::spawn(move || {
            for item in [2, 1, 0] {
                thread::sleep(Duration::from_millis(65));
                let _ = server.write_all(&[item]);
            }
        });
        let mut b = [0_u8; 4];
        let result = transport.read_exact(&mut b);
        assert_eq!(b[0], 3);
        assert!(result.is_err());
        assert!(Instant::now() >= deadline);
        assert_eq!(
            transport.before_io().unwrap_err().kind(),
            io::ErrorKind::TimedOut
        );
        drop(transport);
        trickle.join().unwrap();
    }

    #[test]
    fn only_the_intended_private_address_ranges_are_accepted() {
        for yes in [
            "192.168.0.8",
            "10.1.2.3",
            "172.16.1.1",
            "100.64.0.1",
            "100.127.0.1",
            "fd00::1",
        ] {
            assert!(allowed(yes.parse().unwrap()));
        }
        for no in [
            "127.0.0.1",
            "8.8.8.8",
            "100.128.0.1",
            "0.0.0.0",
            "::1",
            "ff02::1",
            "::ffff:8.8.8.8",
        ] {
            assert!(!allowed(no.parse().unwrap()));
        }
    }
}
