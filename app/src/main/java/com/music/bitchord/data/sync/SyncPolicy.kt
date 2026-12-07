package com.music.bitchord.data.sync

/**
 * Which preferences Cloud Sync and a set-up transfer move between devices, in
 * one place.
 *
 * Every key of the main settings file is either [SYNCED] or [DEVICE_ONLY], and
 * a unit test (SyncPolicyTest) reads the KEY_ constants of AppSettings,
 * CustomizationSettings and DialSettings and fails when one is in neither, so a
 * new setting has to be placed on purpose. A key nobody listed (written by some
 * other part of the app) syncs, unless it matches [DEVICE_ONLY_PREFIXES]: the
 * spec's "when unsure, sync it".
 *
 * Device-only means it describes THIS device rather than the listener's
 * choices: credentials and accounts, hardware (outputs, DAC, Bluetooth delay),
 * paths and folders on this device, refresh rate and performance presets,
 * screen-size layout (tablet layout, the dial grid's rows), caches, and runtime
 * state such as the last player screen. Device-only keys are never uploaded
 * and never applied.
 *
 * The dial pins (speed dial, artist dial, podcasts dial) are SYNCED with their
 * order. The grid's rows are device-only, and pins are stored up to the dial's
 * full size whatever the grid shows, so a device with a smaller grid keeps the
 * pins it cannot show and never rewrites them for the others.
 */
object SyncPolicy {

    /** The main settings file, which [com.music.bitchord.data.settings.AppSettings] owns. */
    const val SETTINGS_FILE = "bitchord_settings"

    /**
     * Song data that syncs per key, journalled like the settings. The device's
     * own history files (`bitchord_device_plays`, `bitchord_played_collections`,
     * `bitchord_last_played`) do not sync; they stay in backups.
     */
    val SONG_DATA_FILES = listOf(
        "song_metadata_fixes",
        "canvas_audio_fixes",
        "bitchord_source_pins",
        "bitchord_original_versions",
        "bitchord_local_playlists",
        "bitchord_offline_playlists",
        "song_audio_fx",
    )

    /** Every file the journal watches. */
    val FILES: List<String> = listOf(SETTINGS_FILE) + SONG_DATA_FILES

    fun isSynced(file: String, key: String): Boolean = when (file) {
        SETTINGS_FILE -> key !in DEVICE_ONLY && DEVICE_ONLY_PREFIXES.none { key.startsWith(it) }
        in SONG_DATA_FILES -> true
        else -> false
    }

    /** The dial pins, which a test checks are synced. */
    val DIAL_PINS = setOf(
        "custom_speed_dial_pins",
        "custom_artist_dial_pins",
        "custom_podcast_dial_pins",
    )

    val DEVICE_ONLY: Set<String> = setOf(
        // Credentials and accounts (most never reach this file; the rest are left out of exports).
        "lastfm_session_key", "lastfm_api_key", "lastfm_secret", "listenbrainz_token", "spotify_spdc_token",
        "paxsenix_api_key", "lastfm_username", "lastfm_enabled", "listenbrainz_enabled",
        "discord_username", "discord_name", "discord_avatar", "discord_rpc_enabled",
        // Music servers set up on this device (their passwords live in the encrypted store).
        "webdav_url", "webdav_username", "smb_host", "smb_share", "smb_base_path", "smb_username",
        // Hardware and audio output.
        "output_pcm_mode", "prefer_usb_dac", "bit_perfect_mode", "usb_allow_fixed_volume",
        "convert_for_limited_dac", "bluetooth_delay_ms", "output_icons",
        // Paths, folders and storage on this device.
        "local_music_folder_uri", "audio_cache_limit_bytes", "hide_folder_art",
        "downloaded_tracks", "downloaded_tracks_metadata", "downloaded_collections",
        "duplicates_kept_apart", "duplicates_play_stream", "duplicates_file_details",
        // Refresh rate and performance.
        "high_performance_mode", "performance_refresh_rate", "performance_mode", "performance_mode_saved",
        "reduce_animation",
        // Screen size and layout of this device.
        "custom_tablet_layout", "custom_tablet_player_full_screen", "custom_speed_dial_rows", "custom_playlists_grid_columns",
        // Caches and runtime state, not choices.
        "last_version_code", "last_player_screen", "app_icon_retired_migrated",
        "custom_last_speed_dial", "custom_last_podcast_dial", "custom_last_dial_new_releases",
        "custom_podcast_shows_for_you", "custom_podcast_shows_title", "custom_podcast_shows_listener",
        // What was searched on this device: history, like the play history files.
        "search_history", "addon_search_history",
        // The on-device Spotify engine and its key: set up on this device.
        "soloist_enabled", "soloist_key",
        // Hardware and screen layout.
        "bluetooth_video_delay_ms", "custom_library_header_offset", "custom_library_quick_tile_height",
    )

    /** Families of device-only keys written under computed names. */
    val DEVICE_ONLY_PREFIXES = listOf("debug_", "developer_", "dial_sync_")

    /**
     * Keys known to sync. Not needed to decide (anything not device-only
     * syncs) but listed so the classification test can tell a new key from a
     * known one.
     */
    val SYNCED: Set<String> = DIAL_PINS + setOf(
        // Explore's categories pinned to its top, in order: the user's, like the dial pins.
        "custom_explore_category_pins",
        // Audio and playback.
        "audio_quality", "audio_quality_wifi", "audio_quality_cellular", "upgrade_length_slack_seconds",
        "audio_quality_download", "wifi_only_downloads", "export_downloads", "download_canvases",
        "sync_downloaded_playlists", "crossfade_seconds", "smart_fade_enabled", "automix_same_album",
        "automix_performance_mode", "skip_silence", "pause_at_zero_volume", "loudness_normalization",
        "sponsorblock_enabled", "sponsorblock_categories", "sponsorblock_toast", "sponsorblock_podcasts",
        "loudness_off_on_speaker", "dolby_atmos", "direct_source_stream", "youtube_hq_audio", "spatial_audio",
        "equalizer_enabled", "equalizer_mode", "equalizer_tone_x", "equalizer_tone_y", "equalizer_focused",
        "equalizer_balance", "equalizer_bands", "playback_speed", "playback_pitch_shift", "playback_reverb", "playback_muffle", "playback_circle", "playback_fx_lock", "autoplay", "shuffle_enabled", "repeat_mode",
        "stop_on_task_removed", "dont_repeat_suggestions", "smart_version_alignment", "episode_video",
        "video_quality_wifi", "video_quality_mobile",
        // Look and feel.
        "theme_mode", "show_nerd_stats", "hide_user_info", "show_listen_together_button", "disable_haptics",
        "keep_home", "top_bar_blur", "hide_volume_bar", "hide_song_status", "hide_player_status_bar",
        "show_queue_history", "reduce_dynamic_blur", "liquid_glass", "ui_flip", "full_bleed_artwork",
        "player_theme", "player_layout", "material_you_scheme", "player_style", "legacy_mesh_gradient",
        // Lyrics and canvas.
        "lyrics_blur", "lyric_word_pop", "canvas_cover_thumbnail", "lyrics_line", "canvas_controls",
        "lyrics_offset_ms", "lyrics_offsets_by_song", "lyrics_baseline_moved", "translation_language",
        "content_country", "animated_canvas", "canvas_over_cellular", "spotify_canvas_auto_hide",
        "prioritize_spotify_canvas", "animated_art_order", "animated_art_enabled", "lyrics_sources",
        "lyrics_sources_seen", "lyrics_source_order", "instrumental_tracks", "prioritize_syllable_sync",
        "ignore_short_lyrics",
        // Library and content.
        "hide_ai_music", "blocked_artists", "ai_marked_channels", "spotify_like_sync", "spotify_algorithm",
        "spotify_played_playlist", "spotify_played_keep", "replay_genres", "write_song_fix_to_file",
        "filter_non_music_audio", "hide_combined_duplicates", "show_cache_folder", "local_music_sort",
        "downloaded_music_sort", "library_sort", "detail_song_sorts", "home_recents_view_type",
        "pinned_playlists",
        // Scrobbling and Discord choices (not the sign-ins).
        "lastfm_endpoint", "lastfm_scrobble_enabled", "lastfm_now_playing", "lastfm_primary_artist_only",
        "scrobble_min_duration", "scrobble_delay_percent", "scrobble_delay_seconds",
        "listenbrainz_primary_artist_only", "discord_use_details", "discord_show_audio_quality",
        "discord_advanced_mode", "discord_status", "discord_activity_type", "discord_activity_name",
        "discord_button_1_text", "discord_button_1_visible", "discord_button_2_text", "discord_button_2_visible",
        "discord_info_dismissed", "signature_api_enabled", "signature_api_url",
        // Customisation.
        "custom_nav_tabs", "custom_compact_canvas_controls", "custom_wavy_progress_bar",
        "custom_glow_progress_bar", "custom_progress_bar_style", "custom_ambient_background", "custom_ambient_static",
        "custom_library_tab_views", "custom_ambient_follows_artwork", "custom_app_color_primary",
        "custom_app_color_secondary", "custom_glass_transparency", "custom_glass_tint", "custom_glass_blur",
        "custom_glass_tint_darkness", "custom_glass_saturation", "custom_clear_glass_style",
        "custom_clear_glass_transparency", "custom_clear_glass_blur", "custom_clear_glass_saturation",
        "custom_clear_glass_tint_darkness", "custom_clear_glass_tint_darkness_light", "custom_clear_glass_tint",
        "custom_glass_defaults_version", "custom_library_source", "custom_mini_player_next",
        "custom_crop_thumbnails", "custom_hidden_home_sections", "custom_generate_playlist_images",
        "custom_playlist_backdrops_off", "custom_podcast_episodes_for_later", "custom_podcast_source", "custom_rss_feeds",
        "custom_dial_parallax", "custom_ambient_style", "custom_start_page", "custom_keep_nav_expanded",
        "custom_mini_player_shape", "custom_seasonal_decorations", "custom_mini_player_color",
        "custom_quick_theme_selected", "custom_quick_theme_custom", "custom_skipped_update", "custom_app_font",
        "custom_allo_weight", "custom_allo_roundness", "custom_allo_optical_size",
        // The dials (pins are in DIAL_PINS).
        "custom_speed_dials", "custom_artist_dial", "custom_feeling_lucky", "custom_lucky_die_style",
        "custom_mixes_dial", "custom_hidden_from_dial", "custom_dial_hidden_labels", "custom_dial_pin_icon",
        "custom_dial_labels", "custom_dial_contoured_edge", "custom_dial_tile_style", "custom_speed_dial_source",
        "custom_spotify_dial_seeds", "custom_play_count_source",
        // NiffMusic's own settings, read on 2026-12-07 (none device-specific).
        "download_canvases_v2", "lossless_audio", "app_font", "lyricsTextPosition",
        "lyricsAnimationStyle", "lyricsGlowEffect", "appleMusicLyricsBlur", "lyricsStandardBlur",
        "lyricsClick", "lyricsTextSize", "spotify_canvas_auto_hide_v2", "stream_when_online",
        "synced_lyrics", "lyrics_in_notification", "play_count_source", "local_music_view_type",
        "downloaded_music_view_type",
    )
}
