package com.custom.astrion.config

/**
 * Works out which HA entities the current layout actually references, so the
 * client can subscribe to just those instead of the whole instance.
 *
 * Why: this HA has ~1,650 entities. `get_states` + `subscribe_events` meant the
 * remote parsed a 0.7 MB seed on every connect and then ~2.6 state_changed
 * events/s forever (chattiest: power/voltage sensors this app never shows) — all
 * on a 1 GB MT6580 with a ~6 MB Java heap. The layout only references ~30.
 *
 * Rather than enumerate every option key that can hold an entity (entity_id,
 * active_entity, target_entity, monitor rows, per-button service targets, the
 * open/stop/close and reverse/forward action maps, conditional children…), this
 * walks the whole options tree and takes any string shaped like an entity id.
 * Over-collecting is harmless — a few extra subscriptions — whereas MISSING one
 * would leave a card permanently blank, so the bias is deliberate.
 */
object EntityRefs {

    // HA entity ids are lowercase `domain.object_id`. Service names like
    // "script.lr_av_off" match too; they're real entities, so subscribing is fine.
    private val ENTITY_ID = Regex("^[a-z][a-z0-9_]*\\.[a-z0-9_]+$")

    fun collect(config: AppConfig): Set<String> {
        val out = sortedSetOf<String>()
        config.pages.forEach { page ->
            page.cards.forEach { card -> walk(card.options, out) }
            // dock_cards too. Missing these meant an entity referenced ONLY by a
            // dock menu was never subscribed, so its tile silently fell back to
            // the menu name -- and it hid, because entities that ALSO appear on
            // the in-hand page (climate.living_room) worked fine while ones that
            // do not (climate.new_master) did not.
            page.dockCards.forEach { card -> walk(card.options, out) }
        }
        // The overlay reads these outside any card, so collect them explicitly —
        // otherwise the filtered subscription would never deliver their updates.
        //
        // EVERY overlay, global and page-scoped alike. A page's overlay names a
        // different room's speaker, cache and gate, and none of those appear on
        // any card — so leaving them out subscribed the app to nothing it needed
        // and the bedroom OSD could never fire: the volume it watched was
        // permanently null, so it never saw a change. Collected for every page
        // regardless of which one is showing, because the subscription is set up
        // once at connect and the user can swipe at any time.
        (listOfNotNull(config.overlay) + config.pages.mapNotNull { it.overlay }).forEach { o ->
            listOfNotNull(o.volumeEntity, o.muteEntity).forEach {
                if (ENTITY_ID.matches(it)) out.add(it)
            }
            // The gate entity too, or the filtered subscription never delivers it
            // and the condition evaluates against a null state forever.
            o.condition?.let { walk(it.options, out) }
        }
        // Page-scoped hotkeys too, not just the global list: a binding that only
        // exists on one page still names an entity, and missing it leaves that
        // card permanently blank (see the over-collect bias noted above).
        val allHotkeys = config.hotkeys + config.longHotkeys + config.doubleHotkeys +
            config.pages.flatMap { it.hotkeys + it.longHotkeys + it.doubleHotkeys }
        allHotkeys.forEach { hk ->
            hk.entityId?.let { if (ENTITY_ID.matches(it)) out.add(it) }
            walk(hk.data, out)
        }
        // The page-control entity is written AND read by the app; without it here
        // the app would never see HA's page changes.
        config.pageEntity?.let { if (ENTITY_ID.matches(it)) out.add(it) }

        // The screensaver's day/night entity is read outside any card, in the
        // activity, so nothing else would ever ask for it -- and an unsubscribed
        // entity is permanently null, which here would silently pin the clock to
        // its night brightness. Collect every remote's, not just this one's:
        // which device block applies is not known here.
        (listOf(config.screensaver) + config.screensaver.devices.values).forEach { sv ->
            sv.dayEntity?.let { if (ENTITY_ID.matches(it)) out.add(it) }
        }
        // The kiosk exit PIN is read in a dialog, not a card, so nothing else
        // asks for it -- and an unsubscribed entity is permanently null, which
        // here silently dropped the check to its 0000 fallback: the real PIN was
        // rejected and the default one let anyone out. Exactly the failure this
        // file's over-collect bias exists to prevent.
        config.ui.kioskPinEntity.let { if (ENTITY_ID.matches(it)) out.add(it) }
        // Status view cards are off the pager but still subscribe like any others.
        config.status?.cards?.forEach { walk(it.options, out) }
        return out
    }

    /**
     * The entities the ACTIVITY reads with the screen dark: what hotkeys,
     * overlays, page following and the screensaver's day/night switch look at.
     * The live subscription narrows to these while nothing is drawn -- see
     * HaClient.setDarkEntities. Card entities are left out on purpose; the
     * full subscription comes back, with a fresh seed, the moment the screen
     * does.
     */
    fun collectDark(config: AppConfig): Set<String> {
        val out = sortedSetOf<String>()
        (listOfNotNull(config.overlay) + config.pages.mapNotNull { it.overlay }).forEach { o ->
            listOfNotNull(o.volumeEntity, o.muteEntity).forEach {
                if (ENTITY_ID.matches(it)) out.add(it)
            }
            o.condition?.let { walk(it.options, out) }
        }
        val allHotkeys = config.hotkeys + config.longHotkeys + config.doubleHotkeys +
            config.pages.flatMap { it.hotkeys + it.longHotkeys + it.doubleHotkeys }
        allHotkeys.forEach { hk ->
            hk.entityId?.let { if (ENTITY_ID.matches(it)) out.add(it) }
            walk(hk.data, out)
        }
        config.pageEntity?.let { if (ENTITY_ID.matches(it)) out.add(it) }
        (listOf(config.screensaver) + config.screensaver.devices.values).forEach { sv ->
            sv.dayEntity?.let { if (ENTITY_ID.matches(it)) out.add(it) }
        }
        return out
    }

    private fun walk(value: Any?, out: MutableSet<String>) {
        when (value) {
            is String -> if (ENTITY_ID.matches(value)) out.add(value)
            is Map<*, *> -> value.values.forEach { walk(it, out) }
            is List<*> -> value.forEach { walk(it, out) }
            else -> {}
        }
    }
}
