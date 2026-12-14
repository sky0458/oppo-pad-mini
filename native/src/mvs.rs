/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs-tables.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
//! Native MVS codec and transactional session candidate; Android integration remains gated.
pub mod bits;
pub mod entropy;
pub mod render;
pub mod decode_task;
pub mod packet;
pub mod session;
mod state;
/// Experimental compile-time cache policies for isolated host competition.
#[doc(hidden)]
pub use state::{Cache,CacheAttribution,DIRECT,HASHED,TWO_WAY,FOUR_WAY,UNCACHED,ENTRY};
mod profile;
