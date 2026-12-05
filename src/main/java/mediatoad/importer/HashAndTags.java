package mediatoad.importer;

import java.math.BigInteger;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
// TODO rename?
class HashAndTags {

	private final BigInteger sha1;
	private final BigInteger md5;
	private final List<ImportedTag> tags;

	private final long added;
	private final long played;
	private final int start;
	private final int complete;
	private final boolean excluded;
	private final long excluded_mod;

	public static HashAndTags sha1(final BigInteger sha1, final List<ImportedTag> tags) {
		return new HashAndTags(sha1, null, tags, 0, 0, 0, 0, false, 0);
	}

	public static HashAndTags md5(final BigInteger md5, final List<ImportedTag> tags) {
		return new HashAndTags(null, md5, tags, 0, 0, 0, 0, false, 0);
	}

	private HashAndTags(
			final BigInteger sha1,
			final BigInteger md5,
			final List<ImportedTag> tags,
			final long added,
			final long played,
			final int start,
			final int complete,
			final boolean excluded,
			final long excluded_mod) {
		this.sha1 = sha1;
		this.md5 = md5;
		this.tags = tags;
		this.added = added;
		this.played = played;
		this.start = start;
		this.complete = complete;
		this.excluded = excluded;
		this.excluded_mod = excluded_mod;
	}

	public BigInteger getSha1() {
		return this.sha1;
	}

	public BigInteger getMd5() {
		return this.md5;
	}

	public Collection<ImportedTag> getTags() {
		if (this.tags == null) return List.of();
		return this.tags;
	}

	public long getAdded() {
		return this.added;
	}
	public long getPlayed() {
		return this.played;
	}
	public int getStart() {
		return this.start;
	}
	public int getComplete() {
		return this.complete;
	}
	public boolean isExcluded() {
		return this.excluded;
	}
	public long getExcluded_mod() {
		return this.excluded_mod;
	}

	@Override
	public String toString() {
		return String.format("HashAndTags{%s, %s, %s}", this.sha1, this.md5, this.tags);
	}

	@Override
	public int hashCode() {
		return Objects.hash(this.sha1, this.md5, this.tags);
	}

	@Override
	public boolean equals(final Object obj) {
		if (obj == null) return false;
		if (this == obj) return true;
		if (!(obj instanceof HashAndTags)) return false;
		final HashAndTags that = (HashAndTags) obj;
		return Objects.equals(this.sha1, that.sha1)
				&& Objects.equals(this.md5, that.md5)
				&& Objects.equals(this.tags, that.tags);
	}

	public static class ImportedTag {
		private final String tag;
		private final String cls;
		private final long mod;
		private final boolean del;

		public ImportedTag(final String tag, final String cls, final long mod, final boolean del) {
			this.tag = tag;
			this.cls = cls;
			this.mod = mod;
			this.del = del;
		}

		public String getTag() {
			return this.tag;
		}

		public String getCls() {
			return this.cls;
		}

		public long getMod() {
			return this.mod;
		}

		public boolean isDel() {
			return this.del;
		}

		@Override
		public String toString() {
			return String.format("Tag{%s, %s, %s, %s}", this.tag, this.cls, this.mod, this.del);
		}

		@Override
		public int hashCode() {
			return Objects.hash(this.tag, this.cls, this.mod, this.del);
		}

		@Override
		public boolean equals(final Object obj) {
			if (obj == null) return false;
			if (this == obj) return true;
			if (!(obj instanceof ImportedTag)) return false;
			final ImportedTag that = (ImportedTag) obj;
			return Objects.equals(this.tag, that.tag)
					&& Objects.equals(this.cls, that.cls)
					&& Objects.equals(this.mod, that.mod)
					&& Objects.equals(this.del, that.del);
		}
	}

}