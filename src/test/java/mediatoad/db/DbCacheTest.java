package mediatoad.db;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;

import mediatoad.FakeTicker;

public class DbCacheTest {

	private MediaDb db;
	private FakeTicker ticker;
	private DbCache undertest;

	@Before
	public void before() throws Exception {
		this.db = mock(MediaDb.class);
		this.ticker = new FakeTicker();
		this.undertest = new DbCache(this.db, (e) -> e.run(), true, this.ticker);
	}

	@Test
	public void itReturnsEmptySet() throws Exception {
		assertEquals(Collections.emptyList(), this.undertest.dirTopTags(Collections.emptySet(), "some/path", FileData.UNDEFINED_COLLECTION));
	}

	@Test
	public void itRefreshesWhenDbChanges() throws Exception {
		final String pathPrefix = "/some/media/dir/path";

		final List<TagFrequency> ret1 = Arrays.asList(new TagFrequency("foo", 1));
		when(this.db.getTopTags(isNull(), eq(pathPrefix), eq(FileData.UNDEFINED_COLLECTION), anyInt())).thenReturn(ret1);
		when(this.db.getWriteCount()).thenReturn(1L);

		assertEquals(ret1, this.undertest.dirTopTags(null, pathPrefix, FileData.UNDEFINED_COLLECTION));
		verify(this.db, times(1)).getTopTags(any(), any(), eq(FileData.UNDEFINED_COLLECTION), anyInt());

		this.ticker.addTime(1, TimeUnit.HOURS);
		assertEquals(ret1, this.undertest.dirTopTags(null, pathPrefix, FileData.UNDEFINED_COLLECTION));
		verify(this.db, times(1)).getTopTags(any(), any(), eq(FileData.UNDEFINED_COLLECTION), anyInt());

		final List<TagFrequency> ret2 = Arrays.asList(new TagFrequency("bar", 1));
		when(this.db.getTopTags(isNull(), eq(pathPrefix), eq(FileData.UNDEFINED_COLLECTION), anyInt())).thenReturn(ret2);
		when(this.db.getWriteCount()).thenReturn(2L);

		this.ticker.addTime(10, TimeUnit.MINUTES);
		assertEquals(ret2, this.undertest.dirTopTags(null, pathPrefix, FileData.UNDEFINED_COLLECTION));
		verify(this.db, times(2)).getTopTags(any(), any(), eq(FileData.UNDEFINED_COLLECTION), anyInt());
	}

	@Test
	public void itPassesCollectionNameWhenGettingTopTags() throws Exception {
		final String pathPrefix = "/some/media/dir/path";
		final int collectionId = 143;

		final List<TagFrequency> ret1 = Arrays.asList(new TagFrequency("foo", 1));
		when(this.db.getTopTags(isNull(), eq(pathPrefix), eq(collectionId), anyInt())).thenReturn(ret1);

		assertEquals(ret1, this.undertest.dirTopTags(null, pathPrefix, collectionId));
		assertEquals(Collections.emptyList(), this.undertest.dirTopTags(null, pathPrefix, FileData.UNDEFINED_COLLECTION));
	}

	@Test
	public void itDoesNotReturnNullNodePrefs() throws Exception {
		assertNotNull(this.undertest.nodePrefs("foo"));
	}

	@Test
	public void itCachesDbPrefs() throws Exception {
		final Map<String, String> ret1 = ImmutableMap.of(DirPrefs.PREF_KEY_FAVOURITE, "true");
		when(this.db.getNodePrefs("nodeId")).thenReturn(ret1);
		when(this.db.getWriteCount()).thenReturn(1L);

		for (int i = 0; i < 3; i++) {
			this.ticker.addTime(10, TimeUnit.MINUTES);
			assertEquals(new DirPrefs(true, false, false), this.undertest.nodePrefs("nodeId"));
		}
		verify(this.db, times(1)).getNodePrefs(anyString());

		final Map<String, String> ret2 = ImmutableMap.of(DirPrefs.PREF_KEY_FAVOURITE, "false");
		when(this.db.getNodePrefs("nodeId")).thenReturn(ret2);
		when(this.db.getWriteCount()).thenReturn(2L);

		for (int i = 0; i < 3; i++) {
			this.ticker.addTime(10, TimeUnit.MINUTES);
			assertEquals(new DirPrefs(false, false, false), this.undertest.nodePrefs("nodeId"));
		}
		verify(this.db, times(2)).getNodePrefs(anyString());
	}

}
