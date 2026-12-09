package mediatoad.db;

import java.io.File;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConfig.Encoding;
import org.sqlite.SQLiteConfig.TransactionMode;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import mediatoad.util.ExConsumer;
import mediatoad.util.ExFunction;

public class MediaDb {

	public static final String COL_FILE = "file";
	public static final String COL_TAG = "tag";

	private final String dbPath;
	private final Connection dbConn;
	protected final AtomicLong writeCounter = new AtomicLong(0L);

	private volatile Consumer<Collection<String>> tagChangeListener;

	public MediaDb (final File dbFile) throws SQLException {
		this("jdbc:sqlite:" + dbFile.getAbsolutePath());
	}

	protected MediaDb(final String dbPath) throws SQLException {
		this.dbPath = dbPath;
		this.dbConn = makeDbConnection(dbPath);
		makeSchema();
		executeSql("PRAGMA optimize;");  // https://sqlite.org/lang_analyze.html
	}

	private void makeSchema () throws SQLException {
		executeSql("CREATE TABLE IF NOT EXISTS files ("
				+ COL_FILE + " STRING NOT NULL PRIMARY KEY, "
				+ "size INT NOT NULL, "
				+ "modified INT NOT NULL, "
				+ "hash STRING NOT NULL, "
				+ "id STRING NOT NULL, "
				+ "auth STRING NOT NULL DEFAULT '0', "
				+ "missing INT(1) NOT NULL DEFAULT 0, "
				+ "md5 STRING, "
				+ "mimetype STRING, "
				+ "collection INT"
				+ ");");
		Sqlite.addColumnIfMissing(this.dbConn, "files", "auth", "STRING NOT NULL DEFAULT '0'");
		Sqlite.addColumnIfMissing(this.dbConn, "files", "missing", "INT(1) NOT NULL DEFAULT 0");
		Sqlite.addColumnIfMissing(this.dbConn, "files", "md5", "STRING");
		Sqlite.addColumnIfMissing(this.dbConn, "files", "mimetype", "STRING");
		Sqlite.addColumnIfMissing(this.dbConn, "files", "collection", "INT");
		executeSql("CREATE INDEX IF NOT EXISTS files_id_auth_mimetype_missing_idx ON files (id,auth,mimetype,missing);");
		executeSql("CREATE INDEX IF NOT EXISTS files_hash_idx ON files (hash);");

		executeSql("CREATE TABLE IF NOT EXISTS tags ("
				+ "file_id STRING NOT NULL, "
				+ COL_TAG + " STRING NOT NULL COLLATE NOCASE, "
				+ "cls STRING NOT NULL COLLATE NOCASE DEFAULT '', "
				+ "modified INT NOT NULL, "
				+ "deleted INT(1) NOT NULL DEFAULT 0, "
				+ "UNIQUE(file_id, " + COL_TAG + ", cls)"  // TODO auto backfill adding cls here?
				+ ");");
		Sqlite.addColumnIfMissing(this.dbConn, "tags", "cls", "STRING NOT NULL COLLATE NOCASE DEFAULT ''");
		executeSql("CREATE INDEX IF NOT EXISTS tags_id_tag_deleted_cls_idx ON tags (file_id,tag COLLATE NOCASE,deleted,cls);");

		executeSql("CREATE TABLE IF NOT EXISTS hashes ("
				+ "hash STRING NOT NULL PRIMARY KEY, "
				+ "id STRING NOT NULL"
				+ ");");
		executeSql("CREATE INDEX IF NOT EXISTS hashes_idx ON hashes (id);");

		executeSql("CREATE TABLE IF NOT EXISTS collections ("
				+ "id INTEGER PRIMARY KEY AUTOINCREMENT, "
				+ "name STRING NOT NULL, "
				+ "UNIQUE(name)"
				+ ");");

		// size column is used to check freshness, as it would be very hard to change these values without changing the file size.
		executeSql("CREATE TABLE IF NOT EXISTS infos ("
				+ "file_id STRING NOT NULL PRIMARY KEY, "
				+ "size INT NOT NULL, "
				+ "duration INT, "
				+ "width INT, "
				+ "height INT"
				+ ");");
		executeSql("CREATE INDEX IF NOT EXISTS infos_width_idx ON infos (width);");
		executeSql("CREATE INDEX IF NOT EXISTS infos_height_idx ON infos (height);");

		executeSql("CREATE TABLE IF NOT EXISTS playback ("
				+ "file_id STRING NOT NULL PRIMARY KEY, "
				+ "added INT NOT NULL DEFAULT 0, "
				+ "last_played INT NOT NULL DEFAULT 0, "
				+ "start_count INT NOT NULL DEFAULT 0, "
				+ "complete_count INT NOT NULL DEFAULT 0, "
				+ "excluded INT(1) NOT NULL DEFAULT 0,"
				+ "excluded_mod INT NOT NULL DEFAULT 0"
				+ ");");
		Sqlite.addColumnIfMissing(this.dbConn, "playback", "added", "INT NOT NULL DEFAULT 0");
		Sqlite.addColumnIfMissing(this.dbConn, "playback", "excluded", "INT(1) NOT NULL DEFAULT 0");
		Sqlite.addColumnIfMissing(this.dbConn, "playback", "excluded_mod", "INT NOT NULL DEFAULT 0");

		executeSql("CREATE TABLE IF NOT EXISTS nodeprefs ("
				+ "id STRING NOT NULL, "
				+ "key STRING NOT NULL, "
				+ "value STRING NOT NULL, "
				+ "UNIQUE(id, key)"
				+ ");");
	}

	public void setTagChangeListener(final Consumer<Collection<String>> tagChangeListener) {
		if (this.tagChangeListener != null) throw new IllegalStateException();
		this.tagChangeListener = tagChangeListener;
	}

	@SuppressWarnings("resource")
	public WritableMediaDb getWritable() throws SQLException {
		final Connection conn = makeDbConnection(this.dbPath);
		conn.setAutoCommit(false);
		return new WritableMediaDb(conn, this.writeCounter, this.tagChangeListener);
	}

	public <E extends Exception> void write (final ExConsumer<WritableMediaDb, E> consumer) throws E, SQLException {
		writeFn(w -> {
			consumer.accept(w);
			return null;
		});
	}

	public <R, E extends Exception> R writeFn(final ExFunction<WritableMediaDb, R, E> consumer) throws E, SQLException {
		try (final Connection conn = makeDbConnection(this.dbPath)) {
			conn.setAutoCommit(false);

			@SuppressWarnings("resource")
			final WritableMediaDb writable = new WritableMediaDb(conn, this.writeCounter, this.tagChangeListener);

			final R ret;
			boolean success = false;
			try {
				ret = consumer.apply(writable);
				success = true;
			}
			finally {
				if (!success) writable.rollbackWithoutThrow();
			}

			writable.commitOrRollback();
			return ret;
		}
	}

	public PreparedStatement prepare(final String sql) throws SQLException {
		try {
			return this.dbConn.prepareStatement(sql);
		}
		catch (final SQLException e) {
			throw new SQLException("Failed to compile query (sql='" + sql + "').", e);
		}
	}

	public long getWriteCount() {
		return this.writeCounter.get();
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	// Files.

	/**
	 * Only for unit tests.
	 */
	// TODO replace with readFileData() ?
	BigInteger readFileAuth(final File file) throws SQLException {
		try (final PreparedStatement st = this.dbConn.prepareStatement("SELECT auth FROM files WHERE file=?;")) {
			st.setString(1, file.getAbsolutePath());
			st.setMaxRows(2);
			try (final ResultSet rs = st.executeQuery()) {
				if (!rs.next()) return null;
				final BigInteger ret = new BigInteger(rs.getString(1), 16);
				if (rs.next()) throw new SQLException("Query for file '" + file.getAbsolutePath() + "' retured more than one result.");
				return ret;
			}
		}
	}

	public String getFilePathForId(final String id) throws SQLException {
		try (final PreparedStatement st = this.dbConn.prepareStatement("SELECT file FROM files WHERE id=?;")) {
			st.setString(1, id);
			st.setMaxRows(2);
			try (final ResultSet rs = st.executeQuery()) {
				if (!rs.next()) return null;
				final String file = rs.getString(1);
				if (rs.next()) throw new SQLException("Query for file '" + id + "' retured more than one result.");
				return file;
			}
		}
	}

	public FileData getFileData(final File file) throws SQLException {
		return readFileDataFromConn(this.dbConn, file);
	}

	protected static FileData readFileDataFromConn(final Connection conn, final File file) throws SQLException {
		try (final PreparedStatement st = conn.prepareStatement("SELECT size, modified, hash, md5, mimetype, id, auth, collection, missing FROM files WHERE file=?;")) {
			st.setString(1, file.getAbsolutePath());
			st.setMaxRows(2);
			try (final ResultSet rs = st.executeQuery()) {
				if (!rs.next()) return null;
				final FileData fileData = new FileData(
						rs.getLong(1),
						rs.getLong(2),
						rs.getString(3),
						rs.getString(4),
						rs.getString(5),
						rs.getString(6),
						new BigInteger(rs.getString(7), 16),
						rs.getInt(8),
						rs.getInt(9) != 0);
				if (rs.next()) throw new SQLException("Query for file '" + file.getAbsolutePath() + "' retured more than one result.");
				return fileData;
			}
		}
	}

	public Collection<String> getAllFilesThatAreNotMarkedAsMissing() throws SQLException {
		try (final PreparedStatement st = this.dbConn.prepareStatement("SELECT file FROM files WHERE missing=0;")) {
			try (final ResultSet rs = st.executeQuery()) {
				final Collection<String> ret = new ArrayList<>();
				while (rs.next()) {
					ret.add(rs.getString(1));
				}
				return ret;
			}
		}
	}

	@SuppressFBWarnings("SQL_INJECTION_JDBC")
	public Collection<String> getFilesWithHash(final Set<BigInteger> authIds, final String hash) throws SQLException {
		final String sql = "SELECT file FROM files WHERE missing=0 AND hash=? AND " + SqlFragments.makeWhereAuth(authIds) + " ORDER BY file ASC;";
		try (final PreparedStatement st = this.dbConn.prepareStatement(sql)) {
			st.setString(1, hash);
			try (final ResultSet rs = st.executeQuery()) {
				final Collection<String> ret = new ArrayList<>();
				while (rs.next()) {
					ret.add(rs.getString(1));
				}
				return ret;
			}
		}
	}

	public String getFileHash(final String id) throws SQLException {
		return getFileHashes(Collections.singleton(id)).get(id);
	}

	public Map<String, String> getFileHashes(final Collection<String> ids) throws SQLException {
		final Map<String, String> ret = new HashMap<>();
		try (final PreparedStatement st = this.dbConn
				.prepareStatement("SELECT hash FROM files WHERE id=?")) {
			for (final String id : ids) {
				st.setString(1, id);
				try (final ResultSet rs = st.executeQuery()) {
					if (!rs.next()) continue;
					ret.put(id, rs.getString(1));
				}
			}
		}
		return ret;
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	// Collections.

	private final Cache<String, Integer> collectionIdCache = CacheBuilder.newBuilder()
			.expireAfterAccess(Duration.ofHours(1))
			.build();

	/**
	 * returns UNDEFINED_COLLECTION for null.
	 * throws if not found.
	 */
	public int readIdForCollection(final String collectionName) throws SQLException {
		if (collectionName == null) return FileData.UNDEFINED_COLLECTION;

		final Integer cached = this.collectionIdCache.getIfPresent(collectionName);
		if (cached != null) return cached;

		final int id = readIdForCollectionFromConn(this.dbConn, collectionName);
		if (id <= FileData.UNDEFINED_COLLECTION) throw new SQLException("Unknown collection name.");

		this.collectionIdCache.put(collectionName, id);
		return id;
	}

	protected static int readIdForCollectionFromConn(final Connection conn, final String collectionName) throws SQLException {
		if (collectionName == null) return FileData.UNDEFINED_COLLECTION;

		if (collectionName.length() < 1 || collectionName.strip().length() != collectionName.length()) {
			throw new SQLException("Invalid collection name.");
		}

		try (final PreparedStatement st = conn.prepareStatement("SELECT id FROM collections WHERE name=?")) {
			st.setString(1, collectionName);
			try (final ResultSet rs = st.executeQuery()) {
				return rs.next() ? rs.getInt(1) : FileData.UNDEFINED_COLLECTION;
			}
		}
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	// File Info; duration, width, height.

	protected FileInfo readInfoCheckingFileSize (final String fileId, final long expectedSize) throws SQLException {
		final PreparedStatement st = this.dbConn.prepareStatement(
				"SELECT size, duration, width, height FROM infos WHERE file_id=?;");
		try {
			st.setString(1, fileId);
			st.setMaxRows(2);
			final ResultSet rs = st.executeQuery();
			try {
				if (!rs.next()) return null;

				final long storedSize = rs.getLong(1);
				final long duration = rs.getLong(2);
				final int width = rs.getInt(3);
				final int height = rs.getInt(4);

				if (rs.next()) throw new SQLException("Query for file_id '" + fileId + "' retured more than one result.");
				if (expectedSize != storedSize) return null;

				return new FileInfo(duration, width, height);
			}
			finally {
				rs.close();
			}
		}
		finally {
			st.close();
		}
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	// Hashes.

	public String canonicalIdForHash (final String hash) throws SQLException {
		return MediaDb.canonicalIdForHashFromConn(this.dbConn, hash);
	}

	/**
	 * hash is lower case hex, from BigInteger.toString(16).
	 */
	protected static String canonicalIdForHashFromConn (final Connection conn, final String hash) throws SQLException {
		final PreparedStatement st = conn.prepareStatement(
				"SELECT id FROM hashes WHERE hash=?;");
		try {
			st.setString(1, hash);
			st.setMaxRows(2);
			final ResultSet rs = st.executeQuery();
			try {
				if (!rs.next()) return null;
				final String id = rs.getString(1);
				if (rs.next()) throw new SQLException("Query for hash '" + hash + "' retured more than one result.");
				return id;
			}
			finally {
				rs.close();
			}
		}
		finally {
			st.close();
		}
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	// Tags.

	public Collection<Tag> getTags(final String fileId, final boolean inclideHidden, final boolean includeDeleted) throws SQLException {
		return getTagsFromConn(this.dbConn, fileId, inclideHidden, includeDeleted);
	}

	protected static Collection<Tag> getTagFromConn(final Connection conn, final String fileId, final String tag, final String cls) throws SQLException {
		try (final PreparedStatement st = conn.prepareStatement(SELECT_FROM_TAGS + "file_id=? AND tag=? AND cls=?")) {
			st.setString(1, fileId);
			st.setString(2, tag);
			st.setString(3, cls);
			return readTagsResultSet(st);
		}
	}

	@SuppressFBWarnings("SQL_INJECTION_JDBC")
	protected static Collection<Tag> getTagsFromConn(final Connection conn, final String fileId, final boolean inclideHidden, final boolean includeDeleted) throws SQLException {
		String query = SELECT_FROM_TAGS + "file_id=?";
		if (!inclideHidden) query += " AND cls NOT LIKE '.%'";
		if (!includeDeleted) query += " AND deleted=0";
		query += " ORDER BY tag ASC, cls ASC";
		try (final PreparedStatement st = conn.prepareStatement(query)) {
			st.setString(1, fileId);
			return readTagsResultSet(st);
		}
	}

	private static final String SELECT_FROM_TAGS = "SELECT tag,cls,modified,deleted FROM tags WHERE ";

	private static Collection<Tag> readTagsResultSet(final PreparedStatement st) throws SQLException {
		try (final ResultSet rs = st.executeQuery()) {
			final Collection<Tag> ret = new ArrayList<>();
			while (rs.next()) {
				ret.add(new Tag(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getInt(4) != 0));
			}
			return ret;
		}
	}

	@SuppressFBWarnings("SQL_INJECTION_JDBC")
	public List<TagFrequency> getTopTags(final Set<BigInteger> authIds, final String pathPrefix, final int collectionId, final int countLimit) throws SQLException {
		final StringBuilder sql = new StringBuilder();
		sql.append("SELECT DISTINCT tag, COUNT(DISTINCT file_id) AS freq FROM files, tags WHERE id=file_id AND deleted=0 AND cls NOT LIKE '.%' AND missing=0 AND");
		if (pathPrefix != null) {
			sql.append(" file LIKE ? ESCAPE ? AND");
		}
		if (collectionId >= FileData.DEFAULT_COLLECTION) {
			sql.append(" collection=? AND");
		}
		SqlFragments.appendWhereAuth(sql, authIds);
		sql.append(" GROUP BY tag ORDER BY freq DESC, tag ASC LIMIT ?;");
		try (final PreparedStatement st = this.dbConn.prepareStatement(sql.toString())) {
			int param = 1;
			if (pathPrefix != null) {
				String pathLike = pathPrefix;
				// TODO what about file systems that use \ ?
				if (!pathLike.endsWith("/")) pathLike += "/";
				st.setString(param++, Sqlite.escapeSearch(pathLike) + "%");
				st.setString(param++, Sqlite.SEARCH_ESC);
			}
			if (collectionId >= FileData.DEFAULT_COLLECTION) {
				st.setInt(param++, collectionId);
			}
			st.setInt(param++, countLimit);
			st.setMaxRows(countLimit);
			return readTagFrequencyResultSet(countLimit, st);
		}
	}

	// FIXME this does not honour auth.
	public List<TagFrequency> getAllTagsNotMissingNotDeleted() throws SQLException {
		final String sql = "SELECT DISTINCT tag, COUNT(DISTINCT file_id) AS freq"
				+ " FROM files, tags"
				+ " WHERE id=file_id"
				+ " AND missing=0"
				+ " AND deleted=0"
				+ " AND cls NOT LIKE '.%'"
				+ " GROUP BY tag"
				+ " ORDER BY tag ASC, freq DESC;";  // Sort order depended on by TagAutocompleter.
		try (final PreparedStatement st = this.dbConn.prepareStatement(sql.toString())) {
			return readTagFrequencyResultSet(1000, st);
		}
	}

	private static List<TagFrequency> readTagFrequencyResultSet(final int count, final PreparedStatement st) throws SQLException {
		try (final ResultSet rs = st.executeQuery()) {
			final List<TagFrequency> ret = new ArrayList<>(count);
			while (rs.next()) {
				ret.add(new TagFrequency(rs.getString(1), rs.getInt(2)));
			}
			return ret;
		}
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	// playback:

	public Playback getPlayback(final String id) throws SQLException {
		return getPlayback(Collections.singleton(id)).get(id);
	}

	public Map<String, Playback> getPlayback(final Collection<String> ids) throws SQLException {
		final Map<String, Playback> ret = new LinkedHashMap<>();
		try (final PreparedStatement st = this.dbConn
				.prepareStatement("SELECT added, last_played, start_count, complete_count, excluded FROM playback WHERE file_id=?")) {
			for (final String id : ids) {
				st.setString(1, id);
				try (final ResultSet rs = st.executeQuery()) {
					if (!rs.next()) continue;
					ret.put(id, new Playback(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getInt(4), rs.getInt(5) != 0));
				}
			}
		}
		return ret;
	}

//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -
	// prefs:

	public Map<String, String> getNodePrefs(final String nodeId) throws SQLException {
		final Map<String, String> ret = new HashMap<>();
		try (final PreparedStatement st = this.dbConn.prepareStatement("SELECT key, value FROM nodeprefs WHERE id=?;")) {
			st.setString(1, nodeId);
			try (final ResultSet rs = st.executeQuery()) {
				while (rs.next()) {
					ret.put(rs.getString(1), rs.getString(2));
				}
				return ret;
			}
		}
	}

	public Map<String, String> getAllNodePref(final String key) throws SQLException {
		final Map<String, String> ret = new HashMap<>();
		try (final PreparedStatement st = this.dbConn.prepareStatement("SELECT id, value FROM nodeprefs WHERE key=?;")) {
			st.setString(1, key);
			try (final ResultSet rs = st.executeQuery()) {
				while (rs.next()) {
					ret.put(rs.getString(1), rs.getString(2));
				}
				return ret;
			}
		}
	}


//	- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -

	private static SQLiteConfig makeDbConfig() throws SQLException {
		final SQLiteConfig c = new SQLiteConfig();
		c.setEncoding(Encoding.UTF8);
		c.setSharedCache(true);
		c.setTransactionMode(TransactionMode.IMMEDIATE);
		c.enforceForeignKeys(true);
		c.setBusyTimeout((int) TimeUnit.SECONDS.toMillis(30));  // Should be longer than MediaMetadataStore.FILE_BATCH_MAX_DURATION.
		return c;
	}

	private static Connection makeDbConnection (final String dbPath) throws SQLException {
		return DriverManager.getConnection(dbPath, makeDbConfig().toProperties());
	}

	protected void executeSql(final String sql) throws SQLException {
		final Statement st = this.dbConn.createStatement();
		try {
			st.executeUpdate(sql);
		}
		catch (final SQLException e) {
			throw new SQLException(String.format("Failed to execute SQL \"%s\".", sql), e);
		}
		finally {
			st.close();
		}
	}

}
