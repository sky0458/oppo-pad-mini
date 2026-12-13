//! Pure WSI lifetime contract. No Vulkan handles or production caller.
//! Resource owners must report actual completion proofs, never infer them
//! from a timeout or submission success. One graphics flight, bounded slots.
const MAX_IMAGES: usize = 8;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Frame {
    generation: u64,
    sequence: u64,
    image: usize,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Error { Invalid, Retired, Busy, Stale, WrongPhase, Overflow }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Phase { Acquired, Submitted, PresentQueued, PresentUnknown }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Flight { frame: Frame, phase: Phase }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Image {
    Available,
    InFlight(Frame),
    Pending(Frame),
    Unknown(Frame),
}

pub struct Retirement {
    generation: u64,
    next: u64,
    count: usize,
    accepting: bool,
    flight: Option<Flight>,
    images: [Image; MAX_IMAGES],
}

impl Retirement {
    pub fn new(generation: u64, count: usize) -> Result<Self, Error> {
        if generation == 0 || count == 0 || count > MAX_IMAGES { return Err(Error::Invalid); }
        Ok(Self { generation, next: 0, count, accepting: true,
            flight: None, images: [Image::Available; MAX_IMAGES] })
    }

    /// Call only after successful acquire and before recording. If acquire
    /// was already issued despite admission failure, the owner must retain it.
    pub fn acquired(&mut self, image: usize) -> Result<Frame, Error> {
        if !self.accepting { return Err(Error::Retired); }
        if image >= self.count { return Err(Error::Invalid); }
        if self.flight.is_some() || self.images[image] != Image::Available { return Err(Error::Busy); }
        let sequence = self.next.checked_add(1).ok_or(Error::Overflow)?;
        self.next = sequence;
        let frame = Frame { generation: self.generation, sequence, image };
        self.flight = Some(Flight { frame, phase: Phase::Acquired });
        self.images[image] = Image::InFlight(frame);
        Ok(frame)
    }

    fn phase(&self, frame: Frame) -> Result<Phase, Error> {
        match self.flight {
            Some(f) if f.frame == frame => Ok(f.phase),
            _ => Err(Error::Stale),
        }
    }

    pub fn submitted(&mut self, frame: Frame) -> Result<(), Error> {
        if self.phase(frame)? != Phase::Acquired { return Err(Error::WrongPhase); }
        self.flight = Some(Flight { frame, phase: Phase::Submitted });
        Ok(())
    }

    /// Successful/suboptimal vkQueuePresentKHR with valid present fence.
    pub fn present_queued(&mut self, frame: Frame) -> Result<(), Error> {
        if self.phase(frame)? != Phase::Submitted { return Err(Error::WrongPhase); }
        self.flight = Some(Flight { frame, phase: Phase::PresentQueued });
        self.images[frame.image] = Image::Pending(frame);
        Ok(())
    }

    /// A failed present without a known completion proof. Do not allow any
    /// future admission or pretend that submit completion releases WSI.
    pub fn present_unknown(&mut self, frame: Frame) -> Result<(), Error> {
        if self.phase(frame)? != Phase::Submitted { return Err(Error::WrongPhase); }
        self.accepting = false;
        self.flight = Some(Flight { frame, phase: Phase::PresentUnknown });
        self.images[frame.image] = Image::Unknown(frame);
        Ok(())
    }

    /// A successful submit fence proves command-buffer/staging reuse only.
    /// If present has not been attempted, keep the acquired image tracked.
    pub fn submit_complete(&mut self, frame: Frame) -> Result<(), Error> {
        match self.phase(frame)? {
            Phase::PresentQueued | Phase::PresentUnknown => { self.flight = None; Ok(()) },
            _ => Err(Error::WrongPhase),
        }
    }

    /// Explicit successful present fence for exactly this generation/frame.
    /// Can arrive before or after submission completion; both are required.
    pub fn present_complete(&mut self, frame: Frame) -> Result<(), Error> {
        if frame.generation != self.generation || frame.image >= self.count
                || self.images[frame.image] != Image::Pending(frame) { return Err(Error::Stale); }
        self.images[frame.image] = Image::Available;
        Ok(())
    }

    /// Only before a successful submit, after a real release-image proof
    /// AND acquire semaphore retirement. Neither proof is manufactured here.
    pub fn acquired_released(&mut self, frame: Frame) -> Result<(), Error> {
        if self.phase(frame)? != Phase::Acquired { return Err(Error::WrongPhase); }
        self.images[frame.image] = Image::Available;
        self.flight = None;
        Ok(())
    }

    /// Timeout, cancellation, resize and device errors stop new admission;
    /// they do not establish any completion proof.
    pub fn retire(&mut self) { self.accepting = false; }

    pub fn safe_to_destroy(&self) -> bool {
        !self.accepting && self.flight.is_none()
            && self.images[..self.count].iter().all(|image| *image == Image::Available)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn submit_is_not_present_and_out_of_order_proofs_work() {
        for present_first in [false, true] {
            let mut owner = Retirement::new(1, 3).unwrap();
            let frame = owner.acquired(0).unwrap();
            owner.submitted(frame).unwrap();
            owner.present_queued(frame).unwrap();
            owner.retire();
            if present_first { owner.present_complete(frame).unwrap(); }
            else { owner.submit_complete(frame).unwrap(); }
            assert!(!owner.safe_to_destroy());
            if present_first { owner.submit_complete(frame).unwrap(); }
            else { owner.present_complete(frame).unwrap(); }
            assert!(owner.safe_to_destroy());
            assert_eq!(owner.acquired(1), Err(Error::Retired));
        }
    }

    #[test]
    fn bounded_flight_and_per_image_reuse() {
        let mut owner = Retirement::new(2, 3).unwrap();
        let a = owner.acquired(0).unwrap();
        assert_eq!(owner.acquired(1), Err(Error::Busy));
        owner.submitted(a).unwrap(); owner.present_queued(a).unwrap();
        owner.submit_complete(a).unwrap();
        assert_eq!(owner.acquired(0), Err(Error::Busy));
        let b = owner.acquired(1).unwrap();
        owner.present_complete(a).unwrap();
        owner.acquired_released(b).unwrap();
        let c = owner.acquired(0).unwrap();
        assert_ne!(a, c);
        assert_eq!(owner.present_complete(a), Err(Error::Stale));
        owner.acquired_released(c).unwrap();
        owner.retire();
        assert!(owner.safe_to_destroy());
    }

    #[test]
    fn unknown_present_and_timeout_never_allow_unsafe_free() {
        let mut owner = Retirement::new(3, 2).unwrap();
        let frame = owner.acquired(0).unwrap();
        owner.submitted(frame).unwrap();
        owner.present_unknown(frame).unwrap();
        owner.submit_complete(frame).unwrap();
        owner.retire();
        assert!(!owner.safe_to_destroy());
        assert_eq!(owner.present_complete(frame), Err(Error::Stale));
        assert_eq!(owner.acquired(1), Err(Error::Retired));
    }

    #[test]
    fn acquired_not_submitted_requires_actual_release() {
        let mut owner = Retirement::new(4, 2).unwrap();
        let frame = owner.acquired(0).unwrap();
        owner.retire();
        assert!(!owner.safe_to_destroy());
        assert_eq!(owner.submit_complete(frame), Err(Error::WrongPhase));
        owner.acquired_released(frame).unwrap();
        assert!(owner.safe_to_destroy());
    }

    #[test]
    fn old_generation_and_duplicate_callbacks_cannot_release_new_owner() {
        let mut a = Retirement::new(5, 1).unwrap();
        let old = a.acquired(0).unwrap();
        let mut b = Retirement::new(6, 1).unwrap();
        let new = b.acquired(0).unwrap();
        b.submitted(new).unwrap(); b.present_queued(new).unwrap(); b.retire();
        assert_eq!(b.submit_complete(old), Err(Error::Stale));
        assert_eq!(b.present_complete(old), Err(Error::Stale));
        b.submit_complete(new).unwrap(); b.present_complete(new).unwrap();
        assert_eq!(b.present_complete(new), Err(Error::Stale));
        assert!(b.safe_to_destroy());
    }

    #[test]
    fn invalid_bounds_and_sequence_overflow_fail_closed() {
        assert!(Retirement::new(0, 3).is_err());
        assert!(Retirement::new(1, 0).is_err());
        assert!(Retirement::new(1, 9).is_err());
        let mut owner = Retirement::new(1, 3).unwrap();
        assert_eq!(owner.acquired(3), Err(Error::Invalid));
        owner.next = u64::MAX;
        assert_eq!(owner.acquired(0), Err(Error::Overflow));
        owner.retire();
        assert!(owner.safe_to_destroy());
    }
}
