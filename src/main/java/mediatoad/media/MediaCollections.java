package mediatoad.media;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;

import org.apache.commons.io.FileUtils;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;

public class MediaCollections {

	private static final String COLLECTION_FILE_NAME = ".collection";
	private static final Cache<String, Optional<String>> CACHE = CacheBuilder.newBuilder()
			.expireAfterWrite(Duration.ofMinutes(1))
			.build();

	public static String forDir(final File dir) throws IOException {
		if (dir == null) throw new IllegalArgumentException("dir is null.");
		if (!dir.exists() || !dir.isDirectory()) throw new IOException("Can not read collection file for non existing directory: " + dir.getAbsolutePath());

		return getFileInDir(dir);
	}

	private static String getFileInDir(final File dir) throws IOException {
		try {
			return CACHE.get(dir.getAbsolutePath(), () -> readFileInDir(dir)).orElse(null);
		}
		catch (final ExecutionException e) {
			throw new IOException(e);
		}
	}

	private static Optional<String> readFileInDir(final File dir) throws IOException {
		final File parentDir = dir.getAbsoluteFile().getParentFile();
		final String parentCollection = parentDir != null ? getFileInDir(parentDir) : null;

		final File file = new File(dir, COLLECTION_FILE_NAME);
		if (!file.exists()) return Optional.ofNullable(parentCollection);

		final List<String> lines = FileUtils.readLines(file, StandardCharsets.UTF_8);
		if (lines.size() < 1) return Optional.empty();

		final String line = lines.get(0).strip();
		if (line.length() < 1) return Optional.empty();

		return Optional.of(line);
	}

}
