package mediatoad.db;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.prometheus.metrics.core.metrics.Histogram;
import io.prometheus.metrics.model.snapshots.Unit;

public class WritableMediaDb implements Closeable {

	private static final Histogram TRANSACTION_DURATION = Histogram.builder()
			.name("db_write_transaction_duration")
			.unit(Unit.SECONDS)
			.classicExponentialUpperBounds(0.01, 2, 13)  // [0.01, 0.02, 0.04, 0.08, 0.16, 0.32, 0.64, 1.28, 2.56, 5.12, 10.24, 20.48, 40.96]
			.help("Duraction of write transactions, irrespective of their outcome.")
			.register();

	private static final Logger LOG = LoggerFactory.getLogger(WritableMediaDb.class);

	private final Connection conn;
	private final AtomicLong writeCounter;
	private final Consumer<Collection<String>> tagChangeListener;

	private final long startTime;
	private final AtomicBoolean committed = new AtomicBoolean(false);

	private final Set<String> fileIdsWithChangedTags = new HashSet<>();

	protected WritableMediaDb(final Connection conn, final AtomicLong writeCounter, final Consumer<Collection<String>> tagChangeListener) throws SQLException {
		if (conn.getAutoCommit()) {
			throw new IllegalArgumentException("AutoCommit must not be enabled.");
		}
		this.conn = conn;
		this.writeCounter = writeCounter;
		this.tagChangeListener = tagChangeListener;
		this.startTime = System.nanoTime();
	}

	@Override
	public void close() throws IOException {
		try {
			try {
				if (!this.committed.get()) this.conn.rollback();
			}
			finally {
				this.conn.close();
			}
		}
		catch (final SQLException e) {
			throw new IOException(e.getMessage(), e);
		}
	}

	/**
	 * for use with try-with-resources.
	 */
	public void commit() throws IOException {
		try {
			commitOrRollback();
		}
		catch (final SQLException e) {
			throw new IOException(e.getMessage(), e);
		}
	}

	protected void commitOrRollback() throws SQLException {
		if (!this.committed.compareAndSet(false, true)) throw new IllegalStateException("Transaction was already committed.");

		try {
			this.conn.commit();
		}
		catch (final SQLException e) {
			rollbackWithoutThrow();
			throw new SQLException("Failed to commit.", e);
		}
		finally {
			TRANSACTION_DURATION.observe(Unit.nanosToSeconds(System.nanoTime() - this.startTime));
		}

		this.writeCounter.incrementAndGet();
		if (this.tagChangeListener != null && this.fileIdsWithChangedTags.size() > 0) this.tagChangeListener.accept(this.fileIdsWithChangedTags);
	}

	protected void rollbackWithoutThrow() {
		try {
			this.conn.rollback();
		}
		catch (final SQLException e) {
			LOG.error("Failed to rollback transaction after exception.", e);
		}
	}

	private void assertNotCommitted() {
		if (this.committed.get()) throw new IllegalStateException("Transaction is already committed.");
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	// File ID.
	// The read methods are here so they are reading from the same transaction as the writes around them.

	protected FileData readFileData (final File file) throws SQLException {
		return MediaDb.readFileDataFromConn(this.conn, file);
	}

	@SuppressFBWarnings(value = "PATH_TRAVERSAL_IN", justification = "file column values are only from the file system.")
	protected Collection<File> filesWithId(final String id) throws SQLException {
		try (final PreparedStatement st = this.conn.prepareStatement("SELECT file FROM files WHERE id=?;")) {
			st.setString(1, id);
			try (final ResultSet rs = st.executeQuery()) {
				final Collection<File> ret = new ArrayList<>();
				while (rs.next()) {
					ret.add(new File(rs.getString(1)));
				}
				return ret;
			}
		}
	}

	@SuppressFBWarnings(value = "PATH_TRAVERSAL_IN", justification = "file column values are only from the file system.")
	protected Collection<FileAndId> filesWithHash(final String hash) throws SQLException {
		try (final PreparedStatement st = this.conn.prepareStatement("SELECT file,id FROM files WHERE hash=?;")) {
			st.setString(1, hash);
			try (final ResultSet rs = st.executeQuery()) {
				final Collection<FileAndId> ret = new ArrayList<>();
				while (rs.next()) {
					ret.add(new FileAndId(new File(rs.getString(1)), rs.getString(2)));
				}
				return ret;
			}
		}
	}

	public String canonicalIdForHash (final String hash) throws SQLException {
		assertNotCommitted();
		return MediaDb.canonicalIdForHashFromConn(this.conn, hash);
	}

	protected Collection<String> hashesForId (final String id) throws SQLException {
		final PreparedStatement st = this.conn.prepareStatement(
				"SELECT hash FROM hashes WHERE id=?;");
		try {
			st.setString(1, id);
			final ResultSet rs = st.executeQuery();
			try {
				final Collection<String> ret = new ArrayList<>();
				while(rs.next()) {
					ret.add(rs.getString(1));
				}
				return ret;
			}
			finally {
				rs.close();
			}
		}
		finally {
			st.close();
		}
	}

	protected void storeFileData (final File file, final FileData fileData) throws SQLException {
		assertNotCommitted();
		final PreparedStatement st = this.conn.prepareStatement(
				"INSERT INTO files (file,size,modified,hash,md5,mimetype,id) VALUES (?,?,?,?,?,?,?);");
		try {
			st.setString(1, file.getAbsolutePath());
			st.setLong(2, fileData.getSize());
			st.setLong(3, fileData.getModified());
			st.setString(4, fileData.getHash());
			st.setString(5, fileData.getMd5());
			st.setString(6, fileData.getMimeType());
			st.setString(7, fileData.getId());
			final int n = st.executeUpdate();
			if (n < 1) throw new SQLException("No insert occured inserting file '" + file.getAbsolutePath() + "'.");
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to store new data for file %s \"%s\".", file, fileData), e);
		}
		finally {
			st.close();
		}
	}

	protected void updateFileData (final File file, final FileData fileData) throws SQLException {
		assertNotCommitted();
		final PreparedStatement st = this.conn.prepareStatement(
				"UPDATE files SET size=?,modified=?,hash=?,md5=?,mimetype=?,id=?,missing=? WHERE file=?;");
		try {
			st.setLong(1, fileData.getSize());
			st.setLong(2, fileData.getModified());
			st.setString(3, fileData.getHash());
			st.setString(4, fileData.getMd5());
			st.setString(5, fileData.getMimeType());
			st.setString(6, fileData.getId());
			st.setBoolean(7, fileData.isMissing());
			st.setString(8, file.getAbsolutePath());
			final int n = st.executeUpdate();
			if (n < 1) throw new SQLException("No update occured updating file '" + file.getAbsolutePath() + "'.");
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to update data for file %s to \"%s\".", file, fileData), e);
		}
		finally {
			st.close();
		}
	}

	protected void updateFileAuth(final File file, final BigInteger auth) throws SQLException {
		assertNotCommitted();
		final PreparedStatement st = this.conn.prepareStatement(
				"UPDATE files SET auth=? WHERE file=?;");
		try {
			st.setString(1, auth.toString(16));
			st.setString(2, file.getAbsolutePath());
			final int n = st.executeUpdate();
			if (n < 1) throw new SQLException("No update occured updating auth '" + file.getAbsolutePath() + "'.");
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to update auth for file %s to \"%s\".", file, auth.toString(16)), e);
		}
		finally {
			st.close();
		}
	}

	protected void setFileMissing(final String file, final boolean missing) throws SQLException {
		setFileMissing(file, missing, true);
	}

	protected void setFileMissing(final String file, final boolean missing, final boolean dbMustChange) throws SQLException {
		assertNotCommitted();
		try (final PreparedStatement st = this.conn.prepareStatement("UPDATE files SET missing=? WHERE file=?;")) {
			st.setBoolean(1, missing);
			st.setString(2, file);
			final int n = st.executeUpdate();
			if (dbMustChange && n < 1) throw new SQLException(String.format("No update occured setting missing=%s for file \"%s\".", missing, file));
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to set missing=%s for file \"%s\".", missing, file), e);
		}
	}

	protected void removeFile (final File file) throws SQLException {
		assertNotCommitted();
		final PreparedStatement st = this.conn.prepareStatement(
				"DELETE FROM files WHERE file=?;");
		try {
			st.setString(1, file.getAbsolutePath());
			final int n = st.executeUpdate();
			if (n < 1) throw new SQLException("No update occured removing file '" + file.getAbsolutePath() + "'.");
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to remove file \"%s\".", file), e);
		}
		finally {
			st.close();
		}
	}

	protected void storeCanonicalId (final String hash, final String id) throws SQLException {
		assertNotCommitted();
		final PreparedStatement st = this.conn.prepareStatement(
				"INSERT INTO hashes (hash,id) VALUES (?,?);");
		try {
			st.setString(1, hash);
			st.setString(2, id);
			final int n = st.executeUpdate();
			if (n < 1) throw new SQLException("No update occured inserting hash '" + hash + "'.");
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to store canonical ID '%s' for hash '%s'.", id, hash), e);
		}
		finally {
			st.close();
		}
	}

	public Collection<String> hashesForMd5(final String md5) throws SQLException {
		try (final PreparedStatement st = this.conn.prepareStatement("SELECT hash FROM files WHERE md5=?;")) {
			st.setString(1, md5);
			try (final ResultSet rs = st.executeQuery()) {
				final Collection<String> ret = new ArrayList<>();
				while (rs.next()) {
					ret.add(rs.getString(1));
				}
				return ret;
			}
		}
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	// Collections.

	/**
	 * WritableMediaDb is short lived, so no point having any more complicated caching logic.
	 * also this used inside a transaction, so can not cache outside this instance as it
	 * might get out of sync with the DB.
	 */
	private final Map<String, Integer> collectionIdsCache = new ConcurrentHashMap<>();

	protected int idForCollection(final String collectionName) throws SQLException {
		if (collectionName == null) return FileData.DEFAULT_COLLECTION;

		final Integer cached = this.collectionIdsCache.get(collectionName);
		if (cached != null) return cached;

		final int existing = MediaDb.readIdForCollectionFromConn(this.conn, collectionName);
		if (existing >= FileData.DEFAULT_COLLECTION) {
			this.collectionIdsCache.put(collectionName, existing);
			return existing;
		}

		assertNotCommitted();
		try (final PreparedStatement st = this.conn.prepareStatement("INSERT INTO collections (name) VALUES (?) RETURNING id")) {
			st.setString(1, collectionName);
			try (final ResultSet rs = st.executeQuery()) {
				if (!rs.next()) throw new SQLException("No result for upserting collection name: " + collectionName);
				return rs.getInt(1);
			}
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to upsert collection name: " + collectionName), e);
		}
	}

	protected void updateFileCollection(final File file, final int collectionId) throws SQLException {
		assertNotCommitted();
		try (final PreparedStatement st = this.conn.prepareStatement("UPDATE files SET collection=? WHERE file=?")) {
			st.setInt(1, collectionId);
			st.setString(2, file.getAbsolutePath());
			final int n = st.executeUpdate();
			if (n < 1) throw new SQLException("No update occured updating collection for '" + file.getAbsolutePath() + "'.");
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to update collection for file %s to \"%s\".", file, collectionId), e);
		}
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	//	Infos.

	protected void storeInfos(final List<FileIdAndInfo> toStore) throws SQLException {
		assertNotCommitted();
		final List<FileIdAndInfo> toInsert = new ArrayList<>();

		final PreparedStatement stUpdate = this.conn.prepareStatement(
				"UPDATE infos SET size=?,duration=?,width=?,height=? WHERE file_id=?;");
		try {
			for (final FileIdAndInfo fai : toStore) {
				stUpdate.setLong(1, fai.getFile().length());
				stUpdate.setLong(2, fai.getInfo().getDurationMillis());
				stUpdate.setInt(3, fai.getInfo().getWidth());
				stUpdate.setInt(4, fai.getInfo().getHeight());
				stUpdate.setString(5, fai.getFileId());
				stUpdate.addBatch();
			}
			final int[] nUpdated = stUpdate.executeBatch();

			for (int i = 0; i < nUpdated.length; i++) {
				if (nUpdated[i] < 1) {
					toInsert.add(toStore.get(i));
				}
			}
		}
		finally {
			stUpdate.close();
		}

		final Set<String> insertedIds = new HashSet<>();
		final PreparedStatement stInsert = this.conn.prepareStatement(
				"INSERT INTO infos (file_id,size,duration,width,height) VALUES (?,?,?,?,?);");
		try {
			for (final FileIdAndInfo fai : toInsert) {
				if (insertedIds.contains(fai.getFileId())) {
					LOG.info("Skipping writing info duplicate file_id into infos table in same batch: {}", fai.getFileId());
					continue;
				}
				insertedIds.add(fai.getFileId());

				stInsert.setString(1, fai.getFileId());
				stInsert.setLong(2, fai.getFile().length());
				stInsert.setLong(3, fai.getInfo().getDurationMillis());
				stInsert.setInt(4, fai.getInfo().getWidth());
				stInsert.setInt(5, fai.getInfo().getHeight());
				stInsert.addBatch();
			}
			final int[] nInserted = stInsert.executeBatch();

			for (int i = 0; i < nInserted.length; i++) {
				if (nInserted[i] < 1) {
					LOG.error("No insert occured inserting key '{}'.", toInsert.get(i).getFile().getAbsolutePath());
				}
			}
		}
		finally {
			stInsert.close();
		}
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	// Tags.

	/**
	 * Returns true if a change was made, otherwise false.
	 * If tag was previously deleted, will re-add it.
	 * Works like mergeTag() except will not update modified if tag and deleted have not changed.
	 */
	public boolean addTag(final String fileId, final String tag, final long modifiled) throws SQLException {
		return addTag(fileId, tag, "", modifiled);
	}

	public boolean addTag(final String fileId, final String tag, final String cls, final long modifiled) throws SQLException {
		return mergeTag(fileId, tag, cls, modifiled, /* deleted= */false, /* updateModified= */false, /* insertOnly= */false);
	}

	public boolean addTagIfNotDeleted(final String fileId, final String tag, final String cls, final long modifiled) throws SQLException {
		return mergeTag(fileId, tag, cls, modifiled, /* deleted= */false, /* updateModified= */false, /* insertOnly= */true);
	}

	public boolean mergeTag(final String fileId, final String tag, final String cls, final long modifiled, final boolean deleted) throws SQLException {
		return mergeTag(fileId, tag, cls, modifiled, /* deleted= */deleted, /* updateModified= */true, /* insertOnly= */false);
	}

	private boolean mergeTag(final String fileId, final String tag, final String cls, final long modifiled, final boolean deleted, final boolean updateModified, final boolean insertOnly) throws SQLException {
		assertNotCommitted();
		final Collection<Tag> existing = MediaDb.getTagFromConn(this.conn, fileId, tag, cls);
		if (existing.size() > 1) throw new IllegalStateException(String.format("DB UNIQUE(file_id, tag) constraint failed: id=%s tag='%s'", fileId, tag));
		if (existing.size() > 0) {
			if (insertOnly) return false;

			final Tag e = existing.iterator().next();
			if (e.getModified() >= modifiled) return false;
			if (e.isDeleted() == deleted && !updateModified) return false;

			setTagModifiedAndDeleted(fileId, tag, cls, deleted, modifiled);

			if (!e.getTag().equals(tag)) {  // tag case changed.
				updateTagString(fileId, tag, cls);
			}

			this.fileIdsWithChangedTags.add(fileId);
			return true;
		}

		try (final PreparedStatement st = this.conn.prepareStatement(
				"INSERT INTO tags (file_id,tag,cls,modified,deleted) VALUES (?,?,?,?,?)")) {
			st.setString(1, fileId);
			st.setString(2, tag);
			st.setString(3, cls);
			st.setLong(4, modifiled);
			st.setBoolean(5, deleted);  // Yes first write might be recoding a deletion.
			final int n = st.executeUpdate();
			if (n < 1) throw new SQLException(String.format("No update occured inserting tag for id=%s: tag='%s' cls='%s'", fileId, tag, cls));

			this.fileIdsWithChangedTags.add(fileId);
			return true;
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to store tag for id=%s: tag='%s' cls='%s'", fileId, tag, cls), e);
		}
	}

	public void setTagModifiedAndDeleted(final String fileId, final String tag, final String cls, final boolean deleted, final long modifiled) throws SQLException {
		assertNotCommitted();
		try (final PreparedStatement st = this.conn.prepareStatement("UPDATE tags SET deleted=?,modified=? WHERE file_id=? AND tag=? AND cls=?")) {
			st.setInt(1, deleted ? 1 : 0);
			st.setLong(2, modifiled);
			st.setString(3, fileId);
			st.setString(4, tag);
			st.setString(5, cls);
			final int n = st.executeUpdate();
			if (n < 1) throw new SQLException(String.format("No update occured setting tag deleted=%s: id=%s tag='%s' cls='%s'", deleted, fileId, tag, cls));

			this.fileIdsWithChangedTags.add(fileId);
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to set tag deleted=%s: id=%s tag='%s' cls='%s'", deleted, fileId, tag, cls), e);
		}
	}

	public void updateTagString(final String fileId, final String tag, final String cls) throws SQLException {
		assertNotCommitted();
		try (final PreparedStatement st = this.conn.prepareStatement("UPDATE tags SET tag=? WHERE file_id=? AND tag=? AND cls=?")) {
			st.setString(1, tag);
			st.setString(2, fileId);
			st.setString(3, tag);
			st.setString(4, cls);
			final int n = st.executeUpdate();
			if (n < 1) throw new SQLException(String.format("No update occured setting tag tag=%s: id=%s tag='%s' cls='%s'", tag, fileId, tag, cls));

			this.fileIdsWithChangedTags.add(fileId);
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to set tag tag=%s: id=%s tag='%s' cls='%s'", tag, fileId, tag, cls), e);
		}
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	// playback:

	public boolean setAddedIfOlder(final String id, final long addedMillis) throws SQLException {
		assertNotCommitted();
		try (final PreparedStatement st = this.conn.prepareStatement(
				"INSERT INTO playback(file_id, added) VALUES(?,?) "
				+ "ON CONFLICT(file_id) DO UPDATE SET added=? WHERE added=0 OR added>?"
				)) {
			st.setString(1, id);
			st.setLong(2, addedMillis);
			st.setLong(3, addedMillis);
			st.setLong(4, addedMillis);
			return st.executeUpdate() == 1;
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to set date added for id=%s.", id), e);
		}
	}

	public boolean setLastPlayedIfNewer(final String id, final long playedMillis) throws SQLException {
		assertNotCommitted();
		try (final PreparedStatement st = this.conn.prepareStatement(
				"INSERT INTO playback(file_id, last_played) VALUES(?,?) "
				+ "ON CONFLICT(file_id) DO UPDATE SET last_played=? WHERE last_played=0 OR last_played<?"
				)) {
			st.setString(1, id);
			st.setLong(2, playedMillis);
			st.setLong(3, playedMillis);
			st.setLong(4, playedMillis);
			return st.executeUpdate() == 1;
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to set date last played for id=%s.", id), e);
		}
	}

	public boolean setStartOrCompleteCountIfLarger(final String id, final int startCount, final int completeCount) throws SQLException {
		assertNotCommitted();
		try (final PreparedStatement st = this.conn.prepareStatement(
				"INSERT INTO playback(file_id, start_count, complete_count) VALUES(?,?,?) "
				+ "ON CONFLICT(file_id) DO UPDATE SET start_count=MAX(start_count,?), complete_count=MAX(complete_count,?) "
				+ "WHERE start_count<? OR complete_count<?"
				)) {
			st.setString(1, id);
			st.setInt(2, startCount);
			st.setInt(3, completeCount);
			st.setInt(4, startCount);
			st.setInt(5, completeCount);
			st.setInt(6, startCount);
			st.setInt(7, completeCount);
			return st.executeUpdate() == 1;
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to set date last played for id=%s.", id), e);
		}
	}

	public void recordPlayback(final String id, final long startTimeMillis, final boolean completed) throws SQLException {
		assertNotCommitted();
		try (final PreparedStatement st = this.conn.prepareStatement(
				"INSERT INTO playback(file_id, last_played, start_count, complete_count) VALUES(?,?,1,?) "
				+ "ON CONFLICT(file_id) DO UPDATE SET last_played=?, start_count=start_count+1, complete_count=complete_count+?"
				)) {
			st.setString(1, id);
			st.setLong(2, startTimeMillis);
			st.setInt(3, completed ? 1 : 0);
			st.setLong(4, startTimeMillis);
			st.setInt(5, completed ? 1 : 0);
			final int n = st.executeUpdate();
			if (n < 1) throw new SQLException(String.format("No update occured recording playback for id=%s.", id));
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to update playback for id=%s.", id), e);
		}
	}

	public boolean setFileExcluded(final String id, final boolean excluded, final long modififedMillis, final boolean dbMustChange) throws SQLException {
		assertNotCommitted();
		try (final PreparedStatement st = this.conn.prepareStatement(
				"INSERT INTO playback(file_id, excluded, excluded_mod) VALUES(?,?,?) "
				+ "ON CONFLICT(file_id) DO UPDATE SET excluded=?, excluded_mod=? WHERE excluded_mod<?"
				)) {
			st.setString(1, id);
			st.setInt(2, excluded ? 1 : 0);
			st.setLong(3, modififedMillis);
			st.setInt(4, excluded ? 1 : 0);
			st.setLong(5, modififedMillis);
			st.setLong(6, modififedMillis);
			final int n = st.executeUpdate();
			if (dbMustChange && n < 1) throw new SQLException(String.format("No update occured setting excluded=%s for id=%s.", excluded, id));
			return n == 1;
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to set excluded=%s for file id=%s.", excluded, id), e);
		}
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	// prefs:

	public void setNodePref(final String nodeId, final String key, final String value) throws SQLException {
		assertNotCommitted();
		try (final PreparedStatement st = this.conn.prepareStatement("DELETE FROM nodeprefs WHERE id=? AND key=?")) {
			st.setString(1, nodeId);
			st.setString(2, key);
			st.executeUpdate();
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to remove prev prefs for %s: key=%s", nodeId, key), e);
		}

		if (value == null) return;

		try (final PreparedStatement st = this.conn.prepareStatement("INSERT INTO nodeprefs (id,key,value) VALUES(?,?,?)")) {
			st.setString(1, nodeId);
			st.setString(2, key);
			st.setString(3, value);
			final int n = st.executeUpdate();
			if (n < 1) throw new SQLException(String.format("No update occured inserting dirpref for %s: key=%s: value='%s'", nodeId, key, value));
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to set dirpref for %s: key=%s value='%s'", nodeId, key, value), e);
		}
	}

}