package mediatoad.db;

import java.io.IOException;
import java.math.BigInteger;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.Ticker;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import mediatoad.db.search.DbSearchParser;

public class DbCache {

	private static final int TOP_TAG_COUNT = 200; // TODO make cache param? sublist cache entries?
	private static final Logger LOG = LoggerFactory.getLogger(DbCache.class);

	private final MediaDb db;
	private final Executor executor;
	private final boolean verboseLog;

	private final LoadingCache<CacheKey, ValueAndVersion<List<TagFrequency>>> dirTopTags;
	private final LoadingCache<CacheKey, ValueAndVersion<List<TagFrequency>>> searchTopTags;
	private final LoadingCache<CacheKey, ValueAndVersion<DirPrefs>> nodePrefs;

	public DbCache(final MediaDb db, final Executor executor, final boolean verboseLog) {
		this(db, executor, verboseLog, Ticker.systemTicker());
	}

	DbCache(final MediaDb db, final Executor executor, final boolean verboseLog, final Ticker ticker) {
		this.db = db;
		this.executor = executor;
		this.verboseLog = verboseLog;
		this.dirTopTags = CacheBuilder.newBuilder()
				.maximumSize(1000L)
				.refreshAfterWrite(Duration.ofMinutes(5))
				.expireAfterWrite(Duration.ofDays(5))
				.ticker(ticker)
				.build(new DirTopTagLoader());
		this.searchTopTags = CacheBuilder.newBuilder()
				.maximumSize(1000L)
				.refreshAfterWrite(Duration.ofMinutes(5))
				.expireAfterWrite(Duration.ofDays(5))
				.ticker(ticker)
				.build(new SearchTopTagLoader());
		this.nodePrefs = CacheBuilder.newBuilder()
				.maximumSize(1000L)
				.refreshAfterWrite(Duration.ofMinutes(5))  // DirServlet explicitly invalidates after write.
				.ticker(ticker)
				.build(new NodePrefLoader());
	}

	/**
	 * null means loading in progress.
	 */
	public List<TagFrequency> dirTopTags(final Set<BigInteger> authIds, final String pathPrefix, final int collectionId) throws SQLException {
		return dirTopTags(authIds, pathPrefix, collectionId, 200);
	}

	public List<TagFrequency> dirTopTags(final Set<BigInteger> authIds, final String pathPrefix, final int collectionId, final long timeoutMillis) throws SQLException {
		return readCacheWithTimeout(this.dirTopTags, new CacheKey(authIds, pathPrefix, collectionId), timeoutMillis);
	}

	/**
	 * null means loading in progress.
	 */
	public List<TagFrequency> searchTopTags(final Set<BigInteger> authIds, final String query) throws SQLException {
		return readCacheWithTimeout(this.searchTopTags, new CacheKey(authIds, query), 200);
	}

	/**
	 * always returns prefs, never defers loading.
	 */
	public DirPrefs nodePrefs(final String nodeId) throws IOException {
		try {
			return this.nodePrefs.get(new CacheKey(null, nodeId)).value;
		}
		catch (final ExecutionException e) {
			if (e.getCause() instanceof IOException) throw (IOException) e.getCause();
			if (e.getCause() instanceof SQLException) throw new IOException(e.getCause());
			throw new IllegalStateException(e);
		}
	}

	public void invalidateNodePrefs(final String nodeId) {
		this.nodePrefs.invalidate(new CacheKey(null, nodeId));
	}

	private <T> T readCacheWithTimeout(final LoadingCache<CacheKey, ValueAndVersion<T>> cache, final CacheKey key, final long timeoutMillis) throws SQLException {
		final ListenableFuture<ValueAndVersion<T>> f = Futures.submit(() -> cache.get(key), this.executor);
		try {
			return f.get(timeoutMillis, TimeUnit.MILLISECONDS).value;
		}
		catch (final InterruptedException | TimeoutException e) {
			return null;  // null indicates loading (empty list returned if no results).
		}
		catch (final ExecutionException e) {
			if (e.getCause() instanceof SQLException) {
				throw (SQLException) e.getCause();
			}
			throw new IllegalStateException(e);
		}
	}

	private class DirTopTagLoader extends DbLoader<List<TagFrequency>> {
		@Override
		public ValueAndVersion<List<TagFrequency>> load(final CacheKey key) throws Exception {
			final long ver = DbCache.this.db.getWriteCount();
			final List<TagFrequency> tags = DbCache.this.db.getTopTags(key.authIds, key.query, key.collectionId, TOP_TAG_COUNT);
			return new ValueAndVersion<>(tags, ver);
		}
	}

	private class SearchTopTagLoader extends DbLoader<List<TagFrequency>> {
		@Override
		public ValueAndVersion<List<TagFrequency>> load(final CacheKey key) throws Exception {
			final long ver = DbCache.this.db.getWriteCount();
			final List<TagFrequency> tags = DbSearchParser.INSTANCE.parseSearchForTags(key.query, key.authIds, key.collectionId).execute(DbCache.this.db, TOP_TAG_COUNT, 0);
			return new ValueAndVersion<>(tags, ver);
		}
	}

	private class NodePrefLoader extends DbLoader<DirPrefs> {
		@Override
		public ValueAndVersion<DirPrefs> load(final CacheKey key) throws Exception {
			final long ver = DbCache.this.db.getWriteCount();
			final DirPrefs prefs = DirPrefs.read(DbCache.this.db, key.query);
			return new ValueAndVersion<>(prefs, ver);
		}
	}

	private abstract class DbLoader<T> extends CacheLoader<CacheKey, ValueAndVersion<T>> {
		@Override
		public ListenableFuture<ValueAndVersion<T>> reload(final CacheKey key, final ValueAndVersion<T> oldValue) throws Exception {
			if (oldValue.version == DbCache.this.db.getWriteCount()) return Futures.immediateFuture(oldValue);
			if (DbCache.this.verboseLog) LOG.info("Scheduled background cache refresh for: {}", key);
			return Futures.submit(() -> load(key), DbCache.this.executor);
		}
	}

	private static class CacheKey {
		final Set<BigInteger> authIds;
		final String query;
		final int collectionId;

		public CacheKey(final Set<BigInteger> authIds, final String query) {
			this(authIds, query, FileData.UNDEFINED_COLLECTION);
		}

		public CacheKey(final Set<BigInteger> authIds, final String query, final int collectionId) {
			this.authIds = authIds;
			this.query = query;
			this.collectionId = collectionId;
		}

		@Override
		public String toString() {
			return String.format("CacheKey{%s, %s}", this.authIds, this.query, this.collectionId);
		}

		@Override
		public int hashCode() {
			return Objects.hash(this.authIds, this.query, this.collectionId);
		}

		@Override
		public boolean equals(final Object obj) {
			if (obj == null) return false;
			if (this == obj) return true;
			if (!(obj instanceof CacheKey)) return false;
			final CacheKey that = (CacheKey) obj;
			return Objects.equals(this.authIds, that.authIds)
					&& Objects.equals(this.query, that.query)
					&& Objects.equals(this.collectionId, that.collectionId);
		}
	}

	private static class ValueAndVersion<T> {
		final T value;
		final long version;

		public ValueAndVersion(final T value, final long version) {
			this.value = value;
			this.version = version;
		}

		@Override
		public int hashCode() {
			return Objects.hash(this.value, this.version);
		}

		@Override
		public boolean equals(final Object obj) {
			if (obj == null) return false;
			if (this == obj) return true;
			if (!(obj instanceof ValueAndVersion)) return false;
			final ValueAndVersion<?> that = (ValueAndVersion<?>) obj;
			return Objects.equals(this.value, that.value)
					&& Objects.equals(this.version, that.version);
		}

	}

}
