//! Disabled Gate C SQLite backend that persists only caller-sealed envelopes.
//!
//! This development backend provides durable quota reservations, generation
//! fences, expiry and recovery for synthetic tests. It has no key provider or
//! cipher and does not claim secure physical erasure of SQLite/WAL pages.

use rusqlite::{Connection, OptionalExtension, params};
use sha2::{Digest, Sha256};
use std::path::{Path, PathBuf};

use crate::{
    EncryptedMemoryEnvelope, MemoryCapacityReservation, MemoryProtectionError,
    MemoryResourcePolicy, MemorySourceTombstone, MemorySourceTombstoneState,
    ProtectedMemoryStorage, StoredMemoryEnvelope, StoredMemoryRecord,
};

/// File-backed, synthetic-only protected Memory contract adapter.
///
/// Callers must seal payloads before `put`; this type cannot inspect or
/// authenticate ciphertext and is not a production key/cipher implementation.
pub struct SyntheticSqliteMemoryStorage {
    path: PathBuf,
}

impl SyntheticSqliteMemoryStorage {
    /// Open a synthetic database and install the isolated development schema.
    pub fn open(path: impl AsRef<Path>) -> Result<Self, MemoryProtectionError> {
        let path = path.as_ref().to_path_buf();
        let connection =
            Connection::open(&path).map_err(|_| MemoryProtectionError::StorageFailure)?;
        connection
            .execute_batch(
                "PRAGMA journal_mode=WAL;
                 PRAGMA synchronous=FULL;
                 PRAGMA foreign_keys=ON;
                 CREATE TABLE IF NOT EXISTS memory_owner_state (
                   owner BLOB PRIMARY KEY NOT NULL CHECK(length(owner)=32),
                   generation INTEGER NOT NULL CHECK(generation>0),
                   last_utc_day INTEGER NOT NULL DEFAULT 0 CHECK(last_utc_day>=0)
                 );
                 CREATE TABLE IF NOT EXISTS memory_clock_state (
                   singleton INTEGER PRIMARY KEY CHECK(singleton=1),
                   last_cutoff_ms INTEGER NOT NULL DEFAULT 0 CHECK(last_cutoff_ms>=0)
                 );
                 INSERT OR IGNORE INTO memory_clock_state(singleton,last_cutoff_ms) VALUES(1,0);
                 CREATE TABLE IF NOT EXISTS memory_capacity_reservations (
                   owner BLOB NOT NULL, reservation_id TEXT NOT NULL, memory_id TEXT NOT NULL,
                   generation INTEGER NOT NULL, body_bytes INTEGER NOT NULL, fts_bytes INTEGER NOT NULL,
                   PRIMARY KEY(owner,reservation_id), UNIQUE(owner,memory_id)
                 );
                 CREATE TABLE IF NOT EXISTS memory_capacity_commits (
                   owner BLOB NOT NULL, reservation_id TEXT NOT NULL, memory_id TEXT NOT NULL,
                   generation INTEGER NOT NULL, body_bytes INTEGER NOT NULL, fts_bytes INTEGER NOT NULL,
                   envelope_digest BLOB NOT NULL CHECK(length(envelope_digest)=32),
                   PRIMARY KEY(owner,reservation_id)
                 );
                 CREATE TABLE IF NOT EXISTS memory_envelopes (
                   owner BLOB NOT NULL, memory_id TEXT NOT NULL, generation INTEGER NOT NULL,
                   key_version INTEGER NOT NULL, nonce BLOB NOT NULL, ciphertext BLOB NOT NULL,
                   aad_digest BLOB NOT NULL, retention_kind INTEGER NOT NULL,
                   created_at_ms INTEGER NOT NULL, expires_at_ms INTEGER NOT NULL,
                   body_bytes INTEGER NOT NULL, fts_bytes INTEGER NOT NULL,
                   active INTEGER NOT NULL CHECK(active IN (0,1)),
                   PRIMARY KEY(owner,memory_id)
                 );
                 CREATE INDEX IF NOT EXISTS memory_envelopes_expiry
                   ON memory_envelopes(active,expires_at_ms);
                 CREATE TABLE IF NOT EXISTS memory_tombstones (
                   owner BLOB NOT NULL, memory_id TEXT NOT NULL,
                   deleted_from_generation INTEGER NOT NULL, generation INTEGER NOT NULL,
                   PRIMARY KEY(owner,memory_id,deleted_from_generation)
                 );
                 CREATE TABLE IF NOT EXISTS memory_source_tombstones (
                   owner BLOB NOT NULL CHECK(length(owner)=32),
                   conversation_binding BLOB NOT NULL CHECK(length(conversation_binding)=32),
                   source_generation INTEGER NOT NULL CHECK(source_generation>=0),
                   tombstone_generation INTEGER NOT NULL CHECK(tombstone_generation>source_generation),
                   operation_id TEXT NOT NULL,
                   state INTEGER NOT NULL CHECK(state IN (0,1)),
                   result_owner_generation INTEGER,
                   PRIMARY KEY(owner,conversation_binding),
                   UNIQUE(owner,operation_id),
                   CHECK((state=0 AND result_owner_generation IS NULL) OR
                         (state=1 AND result_owner_generation>0))
                 );
                 CREATE TABLE IF NOT EXISTS memory_extraction_quota (
                   owner BLOB NOT NULL, utc_day INTEGER NOT NULL, starts INTEGER NOT NULL,
                   PRIMARY KEY(owner,utc_day)
                 );
                 CREATE TABLE IF NOT EXISTS memory_extraction_leases (
                   owner BLOB PRIMARY KEY NOT NULL, lease_id TEXT NOT NULL, utc_day INTEGER NOT NULL,
                   UNIQUE(owner,lease_id)
                 );",
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(Self { path })
    }

    fn connection(&self) -> Result<Connection, MemoryProtectionError> {
        let connection =
            Connection::open(&self.path).map_err(|_| MemoryProtectionError::StorageFailure)?;
        connection
            .execute_batch(
                "PRAGMA synchronous=FULL; PRAGMA foreign_keys=ON; PRAGMA busy_timeout=5000;",
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(connection)
    }

    fn sql_u64(value: u64) -> Result<i64, MemoryProtectionError> {
        i64::try_from(value).map_err(|_| MemoryProtectionError::StorageFailure)
    }

    fn owner_generation(
        connection: &Connection,
        owner: &[u8; 32],
    ) -> Result<u64, MemoryProtectionError> {
        let generation: Option<i64> = connection
            .query_row(
                "SELECT generation FROM memory_owner_state WHERE owner=?1",
                [owner.as_slice()],
                |r| r.get(0),
            )
            .optional()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(generation.unwrap_or(1).max(1) as u64)
    }

    fn ensure_owner(
        connection: &Connection,
        owner: &[u8; 32],
    ) -> Result<(), MemoryProtectionError> {
        connection
            .execute(
                "INSERT OR IGNORE INTO memory_owner_state(owner,generation) VALUES(?1,1)",
                [owner.as_slice()],
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(())
    }

    fn envelope_digest(envelope: &EncryptedMemoryEnvelope) -> [u8; 32] {
        let mut digest = Sha256::new();
        digest.update(envelope.key_version().to_be_bytes());
        digest.update((envelope.nonce().len() as u64).to_be_bytes());
        digest.update(envelope.nonce());
        digest.update((envelope.ciphertext().len() as u64).to_be_bytes());
        digest.update(envelope.ciphertext());
        digest.update(envelope.associated_data_digest());
        digest.update(Self::retention_code(envelope.retention_kind()).to_be_bytes());
        digest.update(envelope.created_at_ms().to_be_bytes());
        digest.update(envelope.expires_at_ms().to_be_bytes());
        digest.finalize().into()
    }

    fn retention_code(kind: crate::MemoryRetentionKind) -> i64 {
        match kind {
            crate::MemoryRetentionKind::Working => 0,
            crate::MemoryRetentionKind::Episodic => 1,
            crate::MemoryRetentionKind::Semantic => 2,
            crate::MemoryRetentionKind::Preference => 3,
        }
    }

    fn decode_stored_envelope(row: &rusqlite::Row<'_>) -> rusqlite::Result<StoredMemoryEnvelope> {
        let generation: i64 = row.get(0)?;
        let envelope = Self::decode_envelope_at(row, 1)?;
        StoredMemoryEnvelope::new(
            generation
                .try_into()
                .map_err(|_| rusqlite::Error::InvalidQuery)?,
            envelope,
        )
        .map_err(|_| rusqlite::Error::InvalidQuery)
    }

    fn decode_memory_record(row: &rusqlite::Row<'_>) -> rusqlite::Result<StoredMemoryRecord> {
        let memory_id: String = row.get(0)?;
        let generation: i64 = row.get(1)?;
        let envelope = Self::decode_envelope_at(row, 2)?;
        let stored = StoredMemoryEnvelope::new(
            generation
                .try_into()
                .map_err(|_| rusqlite::Error::InvalidQuery)?,
            envelope,
        )
        .map_err(|_| rusqlite::Error::InvalidQuery)?;
        StoredMemoryRecord::new(memory_id, stored).map_err(|_| rusqlite::Error::InvalidQuery)
    }

    fn decode_envelope_at(
        row: &rusqlite::Row<'_>,
        offset: usize,
    ) -> rusqlite::Result<EncryptedMemoryEnvelope> {
        let version: i64 = row.get(offset)?;
        let nonce: Vec<u8> = row.get(offset + 1)?;
        let ciphertext: Vec<u8> = row.get(offset + 2)?;
        let digest: Vec<u8> = row.get(offset + 3)?;
        let retention: i64 = row.get(offset + 4)?;
        let created: i64 = row.get(offset + 5)?;
        let expires: i64 = row.get(offset + 6)?;
        let digest: [u8; 32] = digest
            .try_into()
            .map_err(|_| rusqlite::Error::InvalidQuery)?;
        let kind = match retention {
            0 => crate::MemoryRetentionKind::Working,
            1 => crate::MemoryRetentionKind::Episodic,
            2 => crate::MemoryRetentionKind::Semantic,
            3 => crate::MemoryRetentionKind::Preference,
            _ => return Err(rusqlite::Error::InvalidQuery),
        };
        let envelope = EncryptedMemoryEnvelope::new(
            version
                .try_into()
                .map_err(|_| rusqlite::Error::InvalidQuery)?,
            nonce,
            ciphertext,
            digest,
            kind,
            created
                .try_into()
                .map_err(|_| rusqlite::Error::InvalidQuery)?,
        )
        .map_err(|_| rusqlite::Error::InvalidQuery)?;
        if expires < 0 || envelope.expires_at_ms() != expires as u64 {
            return Err(rusqlite::Error::InvalidQuery);
        }
        Ok(envelope)
    }
}

impl ProtectedMemoryStorage for SyntheticSqliteMemoryStorage {
    fn current_generation(&self, owner_binding: [u8; 32]) -> Result<u64, MemoryProtectionError> {
        let connection = self.connection()?;
        Self::owner_generation(&connection, &owner_binding)
    }

    fn reserve_capacity(
        &mut self,
        reservation: MemoryCapacityReservation,
    ) -> Result<MemoryCapacityReservation, MemoryProtectionError> {
        let mut c = self.connection()?;
        let tx = c
            .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let owner = reservation.owner_binding();
        Self::ensure_owner(&tx, owner)?;
        if Self::owner_generation(&tx, owner)? != reservation.generation() {
            return Err(MemoryProtectionError::StaleGeneration);
        }
        let committed: Option<(String, i64, i64, i64)> = tx
            .query_row(
                "SELECT memory_id,generation,body_bytes,fts_bytes FROM memory_capacity_commits WHERE owner=?1 AND reservation_id=?2",
                params![owner.as_slice(), reservation.reservation_id()],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?)),
            )
            .optional()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if let Some((id, generation, body, fts)) = committed {
            if id == reservation.memory_id()
                && generation as u64 == reservation.generation()
                && body as usize == reservation.body_bytes()
                && fts as usize == reservation.logical_fts_source_bytes()
            {
                tx.commit()
                    .map_err(|_| MemoryProtectionError::StorageFailure)?;
                return Ok(reservation);
            }
            return Err(MemoryProtectionError::InvalidReservation);
        }
        let prior: Option<(String, i64, i64, i64)> = tx.query_row(
            "SELECT memory_id,generation,body_bytes,fts_bytes FROM memory_capacity_reservations WHERE owner=?1 AND reservation_id=?2",
            params![owner.as_slice(), reservation.reservation_id()], |r| Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?))).optional()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if let Some((id, generation, body, fts)) = prior {
            if id != reservation.memory_id()
                || generation as u64 != reservation.generation()
                || body as usize != reservation.body_bytes()
                || fts as usize != reservation.logical_fts_source_bytes()
            {
                return Err(MemoryProtectionError::InvalidReservation);
            }
            tx.commit()
                .map_err(|_| MemoryProtectionError::StorageFailure)?;
            return Ok(reservation);
        }
        let policy = MemoryResourcePolicy::ADR_0043_V1;
        let (count, body, fts): (i64,i64,i64) = tx.query_row(
            "SELECT COUNT(*),COALESCE(SUM(body_bytes),0),COALESCE(SUM(fts_bytes),0) FROM memory_envelopes WHERE owner=?1 AND active=1",
            [owner.as_slice()], |r| Ok((r.get(0)?,r.get(1)?,r.get(2)?))).map_err(|_| MemoryProtectionError::StorageFailure)?;
        let (reserved_count, reserved_body_delta, reserved_fts_delta): (i64, i64, i64) = tx
            .query_row(
                "SELECT COALESCE(SUM(CASE WHEN e.memory_id IS NULL THEN 1 ELSE 0 END),0),
                        COALESCE(SUM(r.body_bytes-COALESCE(e.body_bytes,0)),0),
                        COALESCE(SUM(r.fts_bytes-COALESCE(e.fts_bytes,0)),0)
                 FROM memory_capacity_reservations r
                 LEFT JOIN memory_envelopes e ON e.owner=r.owner AND e.memory_id=r.memory_id AND e.active=1
                 WHERE r.owner=?1",
                [owner.as_slice()],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let replaces = tx.query_row("SELECT body_bytes,fts_bytes FROM memory_envelopes WHERE owner=?1 AND memory_id=?2 AND active=1",
            params![owner.as_slice(), reservation.memory_id()], |r| Ok((r.get::<_,i64>(0)?,r.get::<_,i64>(1)?))).optional()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let (old_body, old_fts, old_count) = replaces.map_or((0, 0, 0), |(b, f)| (b, f, 1));
        let item_count = count + reserved_count + i64::from(old_count == 0);
        let body_total = body + reserved_body_delta - old_body + reservation.body_bytes() as i64;
        let fts_total =
            fts + reserved_fts_delta - old_fts + reservation.logical_fts_source_bytes() as i64;
        if item_count > policy.max_active_items() as i64
            || body_total > policy.max_total_body_bytes() as i64
            || fts_total > policy.max_logical_fts_source_bytes() as i64
        {
            return Err(MemoryProtectionError::CapacityExceeded);
        }
        tx.execute(
            "INSERT INTO memory_capacity_reservations VALUES(?1,?2,?3,?4,?5,?6)",
            params![
                owner.as_slice(),
                reservation.reservation_id(),
                reservation.memory_id(),
                Self::sql_u64(reservation.generation())?,
                reservation.body_bytes() as i64,
                reservation.logical_fts_source_bytes() as i64
            ],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.commit()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(reservation)
    }

    fn release_capacity(
        &mut self,
        reservation: &MemoryCapacityReservation,
    ) -> Result<(), MemoryProtectionError> {
        let c = self.connection()?;
        let changed = c.execute("DELETE FROM memory_capacity_reservations WHERE owner=?1 AND reservation_id=?2 AND memory_id=?3 AND generation=?4 AND body_bytes=?5 AND fts_bytes=?6",
            params![reservation.owner_binding().as_slice(),reservation.reservation_id(),reservation.memory_id(),Self::sql_u64(reservation.generation())?,reservation.body_bytes() as i64,reservation.logical_fts_source_bytes() as i64])
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if changed != 1 {
            return Err(MemoryProtectionError::InvalidReservation);
        }
        Ok(())
    }

    fn reserve_extraction(
        &mut self,
        owner: [u8; 32],
        day: u32,
        lease: &str,
    ) -> Result<(), MemoryProtectionError> {
        if lease.is_empty()
            || lease.len() > 128
            || !lease
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
        {
            return Err(MemoryProtectionError::ExtractionLimit);
        }
        let mut c = self.connection()?;
        let tx = c
            .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Self::ensure_owner(&tx, &owner)?;
        let last_day: i64 = tx
            .query_row(
                "SELECT last_utc_day FROM memory_owner_state WHERE owner=?1",
                [owner.as_slice()],
                |row| row.get(0),
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if i64::from(day) < last_day {
            return Err(MemoryProtectionError::ClockRollback);
        }
        let active: bool = tx
            .query_row(
                "SELECT EXISTS(SELECT 1 FROM memory_extraction_leases WHERE owner=?1)",
                [owner.as_slice()],
                |r| r.get(0),
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let starts: i64 = tx
            .query_row(
                "SELECT starts FROM memory_extraction_quota WHERE owner=?1 AND utc_day=?2",
                params![owner.as_slice(), day],
                |r| r.get(0),
            )
            .optional()
            .map_err(|_| MemoryProtectionError::StorageFailure)?
            .unwrap_or(0);
        if !MemoryResourcePolicy::ADR_0043_V1
            .admits_extraction(starts.max(0) as usize, usize::from(active))
        {
            return Err(MemoryProtectionError::ExtractionLimit);
        }
        tx.execute(
            "UPDATE memory_owner_state SET last_utc_day=MAX(last_utc_day,?2) WHERE owner=?1",
            params![owner.as_slice(), day],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute("INSERT INTO memory_extraction_quota VALUES(?1,?2,1) ON CONFLICT(owner,utc_day) DO UPDATE SET starts=starts+1",params![owner.as_slice(),day]).map_err(|_|MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "INSERT INTO memory_extraction_leases VALUES(?1,?2,?3)",
            params![owner.as_slice(), lease, day],
        )
        .map_err(|_| MemoryProtectionError::ExtractionLimit)?;
        tx.commit()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(())
    }

    fn release_extraction(
        &mut self,
        owner: [u8; 32],
        lease: &str,
    ) -> Result<(), MemoryProtectionError> {
        let c = self.connection()?;
        let n = c
            .execute(
                "DELETE FROM memory_extraction_leases WHERE owner=?1 AND lease_id=?2",
                params![owner.as_slice(), lease],
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if n != 1 {
            return Err(MemoryProtectionError::StaleGeneration);
        }
        Ok(())
    }

    fn put(
        &mut self,
        reservation: &MemoryCapacityReservation,
        envelope: EncryptedMemoryEnvelope,
    ) -> Result<(), MemoryProtectionError> {
        self.put_with_source_fences(reservation, envelope, &[])
    }

    fn put_with_source_fences(
        &mut self,
        reservation: &MemoryCapacityReservation,
        envelope: EncryptedMemoryEnvelope,
        source_bindings: &[[u8; 32]],
    ) -> Result<(), MemoryProtectionError> {
        let mut c = self.connection()?;
        let tx = c
            .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let owner = reservation.owner_binding();
        let created = Self::sql_u64(envelope.created_at_ms())?;
        let last_cutoff: i64 = tx
            .query_row(
                "SELECT last_cutoff_ms FROM memory_clock_state WHERE singleton=1",
                [],
                |row| row.get(0),
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if created < last_cutoff {
            return Err(MemoryProtectionError::ClockRollback);
        }
        tx.execute(
            "UPDATE memory_clock_state SET last_cutoff_ms=MAX(last_cutoff_ms,?1) WHERE singleton=1",
            [created],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if Self::owner_generation(&tx, owner)? != reservation.generation() {
            return Err(MemoryProtectionError::StaleGeneration);
        }
        for source_binding in source_bindings {
            let tombstoned: i64 = tx
                .query_row(
                    "SELECT EXISTS(SELECT 1 FROM memory_source_tombstones WHERE owner=?1 AND conversation_binding=?2)",
                    params![owner.as_slice(), source_binding.as_slice()],
                    |row| row.get(0),
                )
                .map_err(|_| MemoryProtectionError::StorageFailure)?;
            if tombstoned != 0 {
                return Err(MemoryProtectionError::StaleGeneration);
            }
        }
        let committed: Option<(String, i64, i64, i64, Vec<u8>)> = tx
            .query_row(
                "SELECT memory_id,generation,body_bytes,fts_bytes,envelope_digest FROM memory_capacity_commits WHERE owner=?1 AND reservation_id=?2",
                params![owner.as_slice(), reservation.reservation_id()],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?, row.get(4)?)),
            )
            .optional()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if let Some((id, generation, body, fts, digest)) = committed {
            let same = id == reservation.memory_id()
                && generation as u64 == reservation.generation()
                && body as usize == reservation.body_bytes()
                && fts as usize == reservation.logical_fts_source_bytes()
                && digest.as_slice() == Self::envelope_digest(&envelope);
            return if same {
                Ok(())
            } else {
                Err(MemoryProtectionError::InvalidReservation)
            };
        }
        let found:Option<(String,i64,i64,i64)>=tx.query_row("SELECT memory_id,generation,body_bytes,fts_bytes FROM memory_capacity_reservations WHERE owner=?1 AND reservation_id=?2",params![owner.as_slice(),reservation.reservation_id()],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?))).optional().map_err(|_|MemoryProtectionError::StorageFailure)?;
        if found
            != Some((
                reservation.memory_id().to_owned(),
                Self::sql_u64(reservation.generation())?,
                reservation.body_bytes() as i64,
                reservation.logical_fts_source_bytes() as i64,
            ))
        {
            return Err(MemoryProtectionError::InvalidReservation);
        }
        tx.execute("INSERT INTO memory_envelopes VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,1) ON CONFLICT(owner,memory_id) DO UPDATE SET generation=excluded.generation,key_version=excluded.key_version,nonce=excluded.nonce,ciphertext=excluded.ciphertext,aad_digest=excluded.aad_digest,retention_kind=excluded.retention_kind,created_at_ms=excluded.created_at_ms,expires_at_ms=excluded.expires_at_ms,body_bytes=excluded.body_bytes,fts_bytes=excluded.fts_bytes,active=1",
            params![owner.as_slice(),reservation.memory_id(),Self::sql_u64(reservation.generation())?,envelope.key_version() as i64,envelope.nonce(),envelope.ciphertext(),envelope.associated_data_digest().as_slice(),Self::retention_code(envelope.retention_kind()),Self::sql_u64(envelope.created_at_ms())?,Self::sql_u64(envelope.expires_at_ms())?,reservation.body_bytes() as i64,reservation.logical_fts_source_bytes() as i64]).map_err(|_|MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "INSERT INTO memory_capacity_commits VALUES(?1,?2,?3,?4,?5,?6,?7)",
            params![
                owner.as_slice(),
                reservation.reservation_id(),
                reservation.memory_id(),
                Self::sql_u64(reservation.generation())?,
                reservation.body_bytes() as i64,
                reservation.logical_fts_source_bytes() as i64,
                Self::envelope_digest(&envelope).as_slice()
            ],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "DELETE FROM memory_capacity_reservations WHERE owner=?1 AND reservation_id=?2",
            params![owner.as_slice(), reservation.reservation_id()],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.commit()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(())
    }

    fn begin_source_tombstone(
        &mut self,
        owner_binding: [u8; 32],
        conversation_binding: [u8; 32],
        source_generation: u64,
        tombstone_generation: u64,
        operation_id: &str,
    ) -> Result<MemorySourceTombstone, MemoryProtectionError> {
        MemorySourceTombstone::new(
            owner_binding,
            conversation_binding,
            source_generation,
            tombstone_generation,
            operation_id.to_owned(),
            MemorySourceTombstoneState::Pending,
            None,
        )?;
        let mut connection = self.connection()?;
        let tx = connection
            .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "INSERT OR IGNORE INTO memory_source_tombstones(owner,conversation_binding,source_generation,tombstone_generation,operation_id,state,result_owner_generation) VALUES(?1,?2,?3,?4,?5,0,NULL)",
            params![
                owner_binding.as_slice(), conversation_binding.as_slice(),
                Self::sql_u64(source_generation)?, Self::sql_u64(tombstone_generation)?, operation_id,
            ],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let stored: (i64, i64, String, i64, Option<i64>) = tx
            .query_row(
                "SELECT source_generation,tombstone_generation,operation_id,state,result_owner_generation FROM memory_source_tombstones WHERE owner=?1 AND conversation_binding=?2",
                params![owner_binding.as_slice(), conversation_binding.as_slice()],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?, row.get(4)?)),
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if stored.0 < 0
            || stored.1 < 0
            || stored.0 as u64 != source_generation
            || stored.1 as u64 != tombstone_generation
            || stored.2 != operation_id
        {
            return Err(MemoryProtectionError::StaleGeneration);
        }
        let state = match stored.3 {
            0 => MemorySourceTombstoneState::Pending,
            1 => MemorySourceTombstoneState::Complete,
            _ => return Err(MemoryProtectionError::StorageFailure),
        };
        let result_generation = stored
            .4
            .map(|value| u64::try_from(value).map_err(|_| MemoryProtectionError::StorageFailure))
            .transpose()?;
        let result = MemorySourceTombstone::new(
            owner_binding,
            conversation_binding,
            source_generation,
            tombstone_generation,
            operation_id.to_owned(),
            state,
            result_generation,
        )?;
        tx.commit()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(result)
    }

    fn source_tombstones(
        &self,
        owner_binding: [u8; 32],
    ) -> Result<Vec<MemorySourceTombstone>, MemoryProtectionError> {
        let connection = self.connection()?;
        let mut statement = connection
            .prepare("SELECT conversation_binding,source_generation,tombstone_generation,operation_id,state,result_owner_generation FROM memory_source_tombstones WHERE owner=?1 ORDER BY conversation_binding")
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let rows = statement
            .query_map([owner_binding.as_slice()], |row| {
                Ok((
                    row.get::<_, Vec<u8>>(0)?,
                    row.get::<_, i64>(1)?,
                    row.get::<_, i64>(2)?,
                    row.get::<_, String>(3)?,
                    row.get::<_, i64>(4)?,
                    row.get::<_, Option<i64>>(5)?,
                ))
            })
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let mut tombstones = Vec::new();
        for row in rows {
            let (binding, source, tombstone, operation_id, state, result) =
                row.map_err(|_| MemoryProtectionError::StorageFailure)?;
            let binding: [u8; 32] = binding
                .try_into()
                .map_err(|_| MemoryProtectionError::StorageFailure)?;
            let source_generation =
                u64::try_from(source).map_err(|_| MemoryProtectionError::StorageFailure)?;
            let tombstone_generation =
                u64::try_from(tombstone).map_err(|_| MemoryProtectionError::StorageFailure)?;
            let state = match state {
                0 => MemorySourceTombstoneState::Pending,
                1 => MemorySourceTombstoneState::Complete,
                _ => return Err(MemoryProtectionError::StorageFailure),
            };
            let result_generation = result
                .map(|value| {
                    u64::try_from(value).map_err(|_| MemoryProtectionError::StorageFailure)
                })
                .transpose()?;
            tombstones.push(MemorySourceTombstone::new(
                owner_binding,
                binding,
                source_generation,
                tombstone_generation,
                operation_id,
                state,
                result_generation,
            )?);
        }
        Ok(tombstones)
    }

    fn complete_source_tombstone(
        &mut self,
        owner_binding: [u8; 32],
        conversation_binding: [u8; 32],
        operation_id: &str,
        result_owner_generation: u64,
    ) -> Result<MemorySourceTombstone, MemoryProtectionError> {
        if result_owner_generation == 0 {
            return Err(MemoryProtectionError::InvalidRequest);
        }
        let mut connection = self.connection()?;
        let tx = connection
            .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute(
                "UPDATE memory_source_tombstones SET state=1,result_owner_generation=?4 WHERE owner=?1 AND conversation_binding=?2 AND operation_id=?3 AND state=0",
                params![owner_binding.as_slice(), conversation_binding.as_slice(), operation_id, Self::sql_u64(result_owner_generation)?],
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let stored: (i64, i64, i64, Option<i64>) = tx
            .query_row(
                "SELECT source_generation,tombstone_generation,state,result_owner_generation FROM memory_source_tombstones WHERE owner=?1 AND conversation_binding=?2 AND operation_id=?3",
                params![owner_binding.as_slice(), conversation_binding.as_slice(), operation_id],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?)),
            )
            .map_err(|_| MemoryProtectionError::StaleGeneration)?;
        if stored.0 < 0
            || stored.1 < 0
            || stored.2 != 1
            || stored.3 != Some(Self::sql_u64(result_owner_generation)?)
        {
            return Err(MemoryProtectionError::StaleGeneration);
        }
        let result = MemorySourceTombstone::new(
            owner_binding,
            conversation_binding,
            u64::try_from(stored.0).map_err(|_| MemoryProtectionError::StorageFailure)?,
            u64::try_from(stored.1).map_err(|_| MemoryProtectionError::StorageFailure)?,
            operation_id.to_owned(),
            MemorySourceTombstoneState::Complete,
            Some(result_owner_generation),
        )?;
        tx.commit()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(result)
    }

    fn get(
        &self,
        owner: [u8; 32],
        id: &str,
        generation: u64,
        time_cutoff_ms: u64,
    ) -> Result<Option<StoredMemoryEnvelope>, MemoryProtectionError> {
        let mut c = self.connection()?;
        let tx = c
            .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Self::ensure_owner(&tx, &owner)?;
        if Self::owner_generation(&tx, &owner)? != generation {
            return Err(MemoryProtectionError::StaleGeneration);
        }
        let cutoff = Self::sql_u64(time_cutoff_ms)?;
        let last_cutoff: i64 = tx
            .query_row(
                "SELECT last_cutoff_ms FROM memory_clock_state WHERE singleton=1",
                [],
                |row| row.get(0),
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if cutoff < last_cutoff {
            return Err(MemoryProtectionError::ClockRollback);
        }
        tx.execute(
            "UPDATE memory_clock_state SET last_cutoff_ms=MAX(last_cutoff_ms,?1) WHERE singleton=1",
            [cutoff],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let result = tx
            .query_row("SELECT generation,key_version,nonce,ciphertext,aad_digest,retention_kind,created_at_ms,expires_at_ms FROM memory_envelopes WHERE owner=?1 AND memory_id=?2 AND active=1 AND generation<=?3 AND expires_at_ms>?4",params![owner.as_slice(),id,Self::sql_u64(generation)?,cutoff],Self::decode_stored_envelope)
            .optional()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.commit()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(result)
    }

    fn list_active(
        &self,
        owner: [u8; 32],
        generation: u64,
        time_cutoff_ms: u64,
        after_memory_id: Option<&str>,
        limit: u16,
    ) -> Result<Vec<StoredMemoryRecord>, MemoryProtectionError> {
        let valid_id = |value: &str| {
            !value.is_empty()
                && value.len() <= 128
                && value
                    .bytes()
                    .all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-')
        };
        if owner.iter().all(|byte| *byte == 0)
            || after_memory_id.is_some_and(|value| !valid_id(value))
            || limit == 0
            || usize::from(limit) > MemoryResourcePolicy::ADR_0043_V1.max_active_items()
        {
            return Err(MemoryProtectionError::InvalidRequest);
        }
        let mut c = self.connection()?;
        let tx = c
            .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Self::ensure_owner(&tx, &owner)?;
        if Self::owner_generation(&tx, &owner)? != generation {
            return Err(MemoryProtectionError::StaleGeneration);
        }
        let cutoff = Self::sql_u64(time_cutoff_ms)?;
        let last_cutoff: i64 = tx
            .query_row(
                "SELECT last_cutoff_ms FROM memory_clock_state WHERE singleton=1",
                [],
                |row| row.get(0),
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if cutoff < last_cutoff {
            return Err(MemoryProtectionError::ClockRollback);
        }
        tx.execute(
            "UPDATE memory_clock_state SET last_cutoff_ms=MAX(last_cutoff_ms,?1) WHERE singleton=1",
            [cutoff],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let records = {
            let mut statement = tx.prepare(
                "SELECT memory_id,generation,key_version,nonce,ciphertext,aad_digest,retention_kind,created_at_ms,expires_at_ms
                 FROM memory_envelopes
                 WHERE owner=?1 AND active=1 AND generation<=?2 AND expires_at_ms>?3
                   AND (?4 IS NULL OR memory_id COLLATE BINARY > ?4)
                 ORDER BY memory_id COLLATE BINARY ASC LIMIT ?5",
            ).map_err(|_| MemoryProtectionError::StorageFailure)?;
            statement
                .query_map(
                    params![
                        owner.as_slice(),
                        Self::sql_u64(generation)?,
                        cutoff,
                        after_memory_id,
                        i64::from(limit)
                    ],
                    Self::decode_memory_record,
                )
                .map_err(|_| MemoryProtectionError::StorageFailure)?
                .collect::<Result<Vec<_>, _>>()
                .map_err(|_| MemoryProtectionError::StorageFailure)?
        };
        tx.commit()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(records)
    }

    fn tombstone(
        &mut self,
        owner: [u8; 32],
        id: &str,
        expected: u64,
    ) -> Result<u64, MemoryProtectionError> {
        let mut c = self.connection()?;
        let tx = c
            .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if let Some(g)=tx.query_row("SELECT generation FROM memory_tombstones WHERE owner=?1 AND memory_id=?2 AND deleted_from_generation=?3",params![owner.as_slice(),id,Self::sql_u64(expected)?],|r|r.get::<_,i64>(0)).optional().map_err(|_|MemoryProtectionError::StorageFailure)?{tx.commit().map_err(|_|MemoryProtectionError::StorageFailure)?;return Ok(g as u64)}
        Self::ensure_owner(&tx, &owner)?;
        if Self::owner_generation(&tx, &owner)? != expected {
            return Err(MemoryProtectionError::StaleGeneration);
        }
        let next = expected
            .checked_add(1)
            .ok_or(MemoryProtectionError::StaleGeneration)?;
        let n = Self::sql_u64(next)?;
        tx.execute(
            "UPDATE memory_owner_state SET generation=?2 WHERE owner=?1",
            params![owner.as_slice(), n],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute("UPDATE memory_envelopes SET active=0,nonce=X'',ciphertext=X'' WHERE owner=?1 AND memory_id=?2",params![owner.as_slice(),id]).map_err(|_|MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "DELETE FROM memory_capacity_reservations WHERE owner=?1 AND memory_id=?2",
            params![owner.as_slice(), id],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "DELETE FROM memory_capacity_commits WHERE owner=?1 AND memory_id=?2",
            params![owner.as_slice(), id],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "INSERT INTO memory_tombstones VALUES(?1,?2,?3,?4)",
            params![owner.as_slice(), id, Self::sql_u64(expected)?, n],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.commit()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(next)
    }

    fn forget_owner(
        &mut self,
        owner: [u8; 32],
        expected: u64,
    ) -> Result<u64, MemoryProtectionError> {
        let mut c = self.connection()?;
        let tx = c
            .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Self::ensure_owner(&tx, &owner)?;
        if Self::owner_generation(&tx, &owner)? != expected {
            return Err(MemoryProtectionError::StaleGeneration);
        }
        let next = expected
            .checked_add(1)
            .ok_or(MemoryProtectionError::StaleGeneration)?;
        tx.execute(
            "UPDATE memory_owner_state SET generation=?2 WHERE owner=?1",
            params![owner.as_slice(), Self::sql_u64(next)?],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "UPDATE memory_envelopes SET active=0,nonce=X'',ciphertext=X'' WHERE owner=?1",
            [owner.as_slice()],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "DELETE FROM memory_capacity_reservations WHERE owner=?1",
            [owner.as_slice()],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "DELETE FROM memory_capacity_commits WHERE owner=?1",
            [owner.as_slice()],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "DELETE FROM memory_tombstones WHERE owner=?1",
            [owner.as_slice()],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "DELETE FROM memory_extraction_quota WHERE owner=?1",
            [owner.as_slice()],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.execute(
            "DELETE FROM memory_extraction_leases WHERE owner=?1",
            [owner.as_slice()],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        tx.commit()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(next)
    }

    fn expire_due(&mut self, cutoff: u64) -> Result<usize, MemoryProtectionError> {
        let mut c = self.connection()?;
        let tx = c
            .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let cutoff = Self::sql_u64(cutoff)?;
        let last_cutoff: i64 = tx
            .query_row(
                "SELECT last_cutoff_ms FROM memory_clock_state WHERE singleton=1",
                [],
                |row| row.get(0),
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        if cutoff < last_cutoff {
            return Err(MemoryProtectionError::ClockRollback);
        }
        tx.execute(
            "UPDATE memory_clock_state SET last_cutoff_ms=MAX(last_cutoff_ms,?1) WHERE singleton=1",
            [cutoff],
        )
        .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let affected: usize = tx
            .query_row(
                "SELECT COUNT(*) FROM memory_envelopes WHERE active=1 AND expires_at_ms<=?1",
                [cutoff],
                |row| row.get::<_, i64>(0),
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?
            .try_into()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        let owners: Vec<Vec<u8>> = {
            let mut s=tx.prepare("SELECT DISTINCT owner FROM memory_envelopes WHERE active=1 AND expires_at_ms<=?1").map_err(|_|MemoryProtectionError::StorageFailure)?;
            s.query_map([cutoff], |r| r.get(0))
                .map_err(|_| MemoryProtectionError::StorageFailure)?
                .collect::<Result<_, _>>()
                .map_err(|_| MemoryProtectionError::StorageFailure)?
        };
        for owner in owners {
            tx.execute(
                "UPDATE memory_owner_state SET generation=generation+1 WHERE owner=?1",
                [owner.as_slice()],
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
            tx.execute("UPDATE memory_envelopes SET active=0,nonce=X'',ciphertext=X'' WHERE owner=?1 AND active=1 AND expires_at_ms<=?2",params![owner.as_slice(),cutoff]).map_err(|_|MemoryProtectionError::StorageFailure)?;
            tx.execute(
                "DELETE FROM memory_capacity_reservations WHERE owner=?1",
                [owner.as_slice()],
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
            tx.execute(
                "DELETE FROM memory_capacity_commits WHERE owner=?1",
                [owner.as_slice()],
            )
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        }
        tx.commit()
            .map_err(|_| MemoryProtectionError::StorageFailure)?;
        Ok(affected)
    }

    fn recover(&mut self) -> Result<(), MemoryProtectionError> {
        let c = self.connection()?;
        c.execute_batch("BEGIN IMMEDIATE; DELETE FROM memory_capacity_reservations; DELETE FROM memory_extraction_leases; COMMIT;").map_err(|_|MemoryProtectionError::StorageFailure)?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::sync::{Arc, Barrier};

    static NEXT: AtomicU64 = AtomicU64::new(0);

    struct TestDb(PathBuf);
    impl TestDb {
        fn new() -> Self {
            Self(std::env::temp_dir().join(format!(
                "serea-memory-storage-{}-{}.sqlite",
                std::process::id(),
                NEXT.fetch_add(1, Ordering::Relaxed)
            )))
        }
    }
    impl Drop for TestDb {
        fn drop(&mut self) {
            let _ = std::fs::remove_file(&self.0);
            let _ = std::fs::remove_file(format!("{}-wal", self.0.display()));
            let _ = std::fs::remove_file(format!("{}-shm", self.0.display()));
        }
    }

    fn reservation(
        owner: [u8; 32],
        id: &str,
        memory: &str,
        generation: u64,
        body: usize,
    ) -> MemoryCapacityReservation {
        MemoryCapacityReservation::new(owner, id.into(), memory.into(), generation, body, body)
            .unwrap()
    }

    fn envelope(
        kind: crate::MemoryRetentionKind,
        created: u64,
        bytes: &[u8],
    ) -> EncryptedMemoryEnvelope {
        EncryptedMemoryEnvelope::new(1, vec![7; 12], bytes.to_vec(), [8; 32], kind, created)
            .unwrap()
    }

    #[test]
    fn sealed_envelopes_and_capacity_survive_reopen_and_recovery() {
        let db = TestDb::new();
        let owner = [3; 32];
        let request = reservation(owner, "reserve-1", "memory-1", 1, 32);
        let mut storage = SyntheticSqliteMemoryStorage::open(&db.0).unwrap();
        let durable = storage.reserve_capacity(request.clone()).unwrap();
        storage.recover().unwrap();
        let durable = storage.reserve_capacity(durable).unwrap();
        let sealed = envelope(
            crate::MemoryRetentionKind::Episodic,
            1_000,
            b"synthetic sealed bytes",
        );
        storage.put(&durable, sealed.clone()).unwrap();
        let committed_replay = storage.reserve_capacity(request.clone()).unwrap();
        storage.put(&committed_replay, sealed.clone()).unwrap();
        let altered_replay = envelope(
            crate::MemoryRetentionKind::Episodic,
            1_000,
            b"different synthetic bytes",
        );
        assert_eq!(
            storage.put(&committed_replay, altered_replay),
            Err(MemoryProtectionError::InvalidReservation)
        );
        drop(storage);

        let storage = SyntheticSqliteMemoryStorage::open(&db.0).unwrap();
        let stored = storage.get(owner, "memory-1", 1, 1_000).unwrap().unwrap();
        assert_eq!(stored.record_generation(), 1);
        assert_eq!(stored.envelope(), &sealed);
        assert_eq!(
            storage.get(owner, "memory-1", 1, 999),
            Err(MemoryProtectionError::ClockRollback)
        );
        let connection = storage.connection().unwrap();
        let ciphertext: Vec<u8> = connection
            .query_row(
                "SELECT ciphertext FROM memory_envelopes WHERE owner=?1 AND memory_id='memory-1'",
                [owner.as_slice()],
                |row| row.get(0),
            )
            .unwrap();
        assert_eq!(ciphertext, b"synthetic sealed bytes");
        connection
            .execute(
                "UPDATE memory_envelopes SET expires_at_ms=expires_at_ms+1 WHERE owner=?1 AND memory_id='memory-1'",
                [owner.as_slice()],
            )
            .unwrap();
        assert_eq!(
            storage.get(owner, "memory-1", 1, 1_000),
            Err(MemoryProtectionError::StorageFailure)
        );
    }

    #[test]
    fn reservations_are_idempotent_field_fenced_and_include_pending_fts_capacity() {
        let db = TestDb::new();
        let owner = [5; 32];
        let mut storage = SyntheticSqliteMemoryStorage::open(&db.0).unwrap();
        let first = MemoryCapacityReservation::new(
            owner,
            "reserve-1".into(),
            "memory-1".into(),
            1,
            10,
            5 * 1024 * 1024,
        )
        .unwrap();
        assert_eq!(storage.reserve_capacity(first.clone()).unwrap(), first);
        assert_eq!(storage.reserve_capacity(first.clone()).unwrap(), first);
        let changed_replay = MemoryCapacityReservation::new(
            owner,
            "reserve-1".into(),
            "memory-1".into(),
            1,
            11,
            5 * 1024 * 1024,
        )
        .unwrap();
        assert_eq!(
            storage.reserve_capacity(changed_replay),
            Err(MemoryProtectionError::InvalidReservation)
        );
        let over_capacity = MemoryCapacityReservation::new(
            owner,
            "reserve-2".into(),
            "memory-2".into(),
            1,
            10,
            4 * 1024 * 1024,
        )
        .unwrap();
        assert_eq!(
            storage.reserve_capacity(over_capacity),
            Err(MemoryProtectionError::CapacityExceeded)
        );
        storage.release_capacity(&first).unwrap();
        assert_eq!(
            storage.release_capacity(&first),
            Err(MemoryProtectionError::InvalidReservation)
        );
    }

    #[test]
    fn list_active_is_owner_scoped_stably_paginated_and_preserves_record_generation() {
        let db = TestDb::new();
        let owner = [11; 32];
        let other_owner = [12; 32];
        let mut storage = SyntheticSqliteMemoryStorage::open(&db.0).unwrap();
        for (id, owner_id) in [
            ("memory-a", owner),
            ("memory-b", owner),
            ("memory-c", other_owner),
        ] {
            let request = reservation(owner_id, &format!("reserve-{id}"), id, 1, 8);
            storage.reserve_capacity(request.clone()).unwrap();
            storage
                .put(
                    &request,
                    envelope(crate::MemoryRetentionKind::Episodic, 0, id.as_bytes()),
                )
                .unwrap();
        }
        storage.tombstone(owner, "memory-a", 1).unwrap();
        let page1 = storage.list_active(owner, 2, 1, None, 1).unwrap();
        assert_eq!(page1.len(), 1);
        assert_eq!(page1[0].memory_id(), "memory-b");
        assert_eq!(page1[0].record().record_generation(), 1);
        let page2 = storage
            .list_active(owner, 2, 1, Some("memory-b"), 1)
            .unwrap();
        assert!(page2.is_empty());
        assert_eq!(
            storage.list_active(owner, 2, 1, None, 0),
            Err(MemoryProtectionError::InvalidRequest)
        );
    }

    #[test]
    fn replacement_reservations_account_only_for_the_size_delta() {
        let db = TestDb::new();
        let owner = [8; 32];
        let mut storage = SyntheticSqliteMemoryStorage::open(&db.0).unwrap();
        let initial = MemoryCapacityReservation::new(
            owner,
            "reserve-1".into(),
            "memory-1".into(),
            1,
            10,
            5 * 1024 * 1024,
        )
        .unwrap();
        storage.reserve_capacity(initial.clone()).unwrap();
        storage
            .put(
                &initial,
                envelope(crate::MemoryRetentionKind::Episodic, 0, b"initial"),
            )
            .unwrap();

        let replacement = MemoryCapacityReservation::new(
            owner,
            "reserve-2".into(),
            "memory-1".into(),
            1,
            12,
            5 * 1024 * 1024,
        )
        .unwrap();
        storage.reserve_capacity(replacement).unwrap();
        let additional = MemoryCapacityReservation::new(
            owner,
            "reserve-3".into(),
            "memory-2".into(),
            1,
            12,
            3 * 1024 * 1024,
        )
        .unwrap();
        storage.reserve_capacity(additional).unwrap();
    }

    #[test]
    fn tombstone_and_owner_forget_fence_reads_and_clear_envelope_bytes() {
        let db = TestDb::new();
        let owner = [6; 32];
        let mut storage = SyntheticSqliteMemoryStorage::open(&db.0).unwrap();
        let item = reservation(owner, "reserve-1", "memory-1", 1, 8);
        storage.reserve_capacity(item.clone()).unwrap();
        storage
            .put(
                &item,
                envelope(crate::MemoryRetentionKind::Episodic, 0, b"ciphertext"),
            )
            .unwrap();
        assert_eq!(storage.tombstone(owner, "memory-1", 1).unwrap(), 2);
        assert_eq!(storage.tombstone(owner, "memory-1", 1).unwrap(), 2);
        assert_eq!(
            storage.get(owner, "memory-1", 2, 7 * 86_400_000).unwrap(),
            None
        );
        let connection = storage.connection().unwrap();
        let remaining: i64 = connection.query_row(
            "SELECT length(ciphertext) FROM memory_envelopes WHERE owner=?1 AND memory_id='memory-1'",
            [owner.as_slice()], |row| row.get(0),
        ).unwrap();
        assert_eq!(remaining, 0);
        drop(connection);
        storage
            .reserve_extraction(owner, 20_000, "lease-1")
            .unwrap();
        assert_eq!(storage.forget_owner(owner, 2).unwrap(), 3);
        assert_eq!(
            storage.forget_owner(owner, 2),
            Err(MemoryProtectionError::StaleGeneration)
        );
        let connection = storage.connection().unwrap();
        let retained_private_rows: i64 = connection
            .query_row(
                "SELECT (SELECT COUNT(*) FROM memory_tombstones WHERE owner=?1) +
                        (SELECT COUNT(*) FROM memory_extraction_quota WHERE owner=?1) +
                        (SELECT COUNT(*) FROM memory_extraction_leases WHERE owner=?1)",
                [owner.as_slice()],
                |row| row.get(0),
            )
            .unwrap();
        assert_eq!(retained_private_rows, 0);
    }

    #[test]
    fn extraction_quota_persists_across_release_and_recovery() {
        let db = TestDb::new();
        let owner = [7; 32];
        let mut storage = SyntheticSqliteMemoryStorage::open(&db.0).unwrap();
        for i in 0..20 {
            let lease = format!("lease-{i}");
            storage.reserve_extraction(owner, 20_000, &lease).unwrap();
            assert_eq!(
                storage.reserve_extraction(owner, 20_000, "concurrent"),
                Err(MemoryProtectionError::ExtractionLimit)
            );
            if i % 2 == 0 {
                storage.release_extraction(owner, &lease).unwrap();
            } else {
                storage.recover().unwrap();
            }
        }
        assert_eq!(
            storage.reserve_extraction(owner, 19_999, "clock-rollback"),
            Err(MemoryProtectionError::ClockRollback)
        );
        assert_eq!(
            storage.reserve_extraction(owner, 20_000, "daily-limit"),
            Err(MemoryProtectionError::ExtractionLimit)
        );
        storage
            .reserve_extraction(owner, 20_001, "next-day")
            .unwrap();
    }

    #[test]
    fn concurrent_put_and_delete_cannot_resurrect_a_tombstoned_memory() {
        let db = TestDb::new();
        let owner = [9; 32];
        let request = reservation(owner, "reserve-race", "memory-race", 1, 16);
        let mut storage = SyntheticSqliteMemoryStorage::open(&db.0).unwrap();
        let durable = storage.reserve_capacity(request).unwrap();
        let put_storage = SyntheticSqliteMemoryStorage::open(&db.0).unwrap();
        let delete_storage = SyntheticSqliteMemoryStorage::open(&db.0).unwrap();
        let barrier = Arc::new(Barrier::new(3));

        let put_barrier = Arc::clone(&barrier);
        let put = std::thread::spawn(move || {
            let mut storage = put_storage;
            put_barrier.wait();
            storage.put(
                &durable,
                envelope(
                    crate::MemoryRetentionKind::Semantic,
                    10,
                    b"sealed race bytes",
                ),
            )
        });
        let delete_barrier = Arc::clone(&barrier);
        let delete = std::thread::spawn(move || {
            let mut storage = delete_storage;
            delete_barrier.wait();
            storage.tombstone(owner, "memory-race", 1)
        });

        barrier.wait();
        let put_result = put.join().unwrap();
        assert_eq!(delete.join().unwrap(), Ok(2));
        assert!(matches!(
            put_result,
            Ok(()) | Err(MemoryProtectionError::StaleGeneration)
        ));

        let reopened = SyntheticSqliteMemoryStorage::open(&db.0).unwrap();
        assert_eq!(reopened.get(owner, "memory-race", 2, 10).unwrap(), None);
        let connection = reopened.connection().unwrap();
        let (active, nonce, ciphertext): (i64, Vec<u8>, Vec<u8>) = connection
            .query_row(
                "SELECT active,nonce,ciphertext FROM memory_envelopes WHERE owner=?1 AND memory_id='memory-race'",
                [owner.as_slice()],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
            )
            .unwrap_or((0, Vec::new(), Vec::new()));
        assert_eq!(active, 0);
        assert!(nonce.is_empty());
        assert!(ciphertext.is_empty());
    }

    #[test]
    fn expiry_advances_generation_once_and_keeps_other_active_records_readable() {
        let db = TestDb::new();
        let owner = [4; 32];
        let mut storage = SyntheticSqliteMemoryStorage::open(&db.0).unwrap();
        let working = reservation(owner, "reserve-1", "memory-1", 1, 8);
        storage.reserve_capacity(working.clone()).unwrap();
        storage
            .put(
                &working,
                envelope(crate::MemoryRetentionKind::Working, 0, b"expired"),
            )
            .unwrap();
        let episodic = reservation(owner, "reserve-2", "memory-2", 1, 8);
        storage.reserve_capacity(episodic.clone()).unwrap();
        storage
            .put(
                &episodic,
                envelope(crate::MemoryRetentionKind::Episodic, 0, b"retained"),
            )
            .unwrap();

        assert_eq!(
            storage.get(owner, "memory-1", 1, 7 * 86_400_000).unwrap(),
            None
        );
        assert_eq!(
            storage.expire_due(7 * 86_400_000 - 1),
            Err(MemoryProtectionError::ClockRollback)
        );
        assert_eq!(storage.expire_due(7 * 86_400_000).unwrap(), 1);
        assert_eq!(
            storage.get(owner, "memory-1", 2, 7 * 86_400_000).unwrap(),
            None
        );
        let surviving = storage
            .get(owner, "memory-2", 2, 7 * 86_400_000)
            .unwrap()
            .unwrap();
        assert_eq!(surviving.record_generation(), 1);
        assert_eq!(storage.expire_due(7 * 86_400_000).unwrap(), 0);
    }
}
