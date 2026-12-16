// SPDX-License-Identifier: GPL-3.0-or-later
#![forbid(unsafe_code)]

pub mod admission;

mod groups;
mod srp;

pub mod control;

pub mod records;

pub mod transport;

#[cfg(all(test, unix))]
mod handshake_test;

pub mod control_records;

pub mod negotiation;

pub mod secure_video;

pub mod access_units;

pub mod live;

pub mod presentation;
