package mediatoad.ui.templates;

import java.util.List;

public class NodeIndexScope {

	public final String title;
	public final ResultGroupScope favourites;
	public final List<ResultGroupScope> collections;
	public final ResultGroupScope results;
	public final boolean show_list_link_row;
	public final boolean show_prefs;
	public final boolean is_favourite;
	public final boolean is_sort_modified;
	public final boolean is_video_thumbs;
	public final String node_id;
	public final String node_file_name;
	public final String node_total_size;

	public NodeIndexScope(
			final String title,
			final ResultGroupScope favourites,
			final List<ResultGroupScope> collections,
			final ResultGroupScope results,
			final boolean show_list_link_row,
			final boolean show_prefs,
			final boolean is_favourite,
			final boolean is_sort_modified,
			final boolean is_video_thumbs,
			final String node_id,
			final String node_file_name,
			final String node_total_size) {
		this.title = title;
		this.node_id = node_id;
		this.show_list_link_row = show_list_link_row;
		this.show_prefs = show_prefs;
		this.is_favourite = is_favourite;
		this.is_sort_modified = is_sort_modified;
		this.is_video_thumbs = is_video_thumbs;
		this.node_file_name = node_file_name;
		this.node_total_size = node_total_size;
		this.favourites = favourites;
		this.collections = collections;
		this.results = results;
	}

	public boolean has_favourites() {
		return this.favourites != null && this.favourites.list_items.size() > 0;
	}

	public boolean has_collections() {
		return this.collections != null && this.collections.size() > 0;
	}

	public boolean has_results() {
		return this.results != null && this.results.list_items.size() > 0;
	}

}
