package codes.noli.sniffreader.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import codes.noli.sniffreader.R
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import codes.noli.sniffreader.data.Library
import codes.noli.sniffreader.data.RunningAnalysis
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.SyncLine
import codes.noli.sniffreader.domain.AudioDownload
import codes.noli.sniffreader.domain.AuthorShelf
import codes.noli.sniffreader.domain.BookCollection
import codes.noli.sniffreader.domain.BookStep
import codes.noli.sniffreader.domain.step
import codes.noli.sniffreader.domain.BookSort
import codes.noli.sniffreader.domain.GenreShelf
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.byline
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.Recency
import codes.noli.sniffreader.domain.SeriesRules
import codes.noli.sniffreader.domain.SeriesShelf
import codes.noli.sniffreader.domain.Shelf
import codes.noli.sniffreader.domain.Shelves
import codes.noli.sniffreader.domain.Where
import codes.noli.sniffreader.domain.of

data class HomeActions(
    val onSync: () -> Unit = {},
    val onSettings: () -> Unit = {},
    val onSignInAgain: () -> Unit = {},
    val onTab: (HomeTab) -> Unit = {},
    val onSort: (BookSort) -> Unit = {},
    val onShelf: (Shelf) -> Unit = {},
    val onPlace: (Where) -> Unit = {},
    /** The hero: go straight back into the book. */
    val onRead: (LibraryBook) -> Unit = {},
    val onListen: (LibraryBook) -> Unit = {},
    val onBook: (LibraryBook) -> Unit = {},
    val onSeries: (SeriesShelf) -> Unit = {},
    val onAuthor: (AuthorShelf) -> Unit = {},
    val onGenre: (GenreShelf) -> Unit = {},
    val onCollection: (BookCollection) -> Unit = {},
    val onSearch: () -> Unit = {},
    val onChooseFolder: () -> Unit = {},
    val onAudio: (Long) -> Unit = {},
)

internal val SERIES_COVER = 96.dp
internal val BOOK_COVER = 100.dp
/** A recording's square cover beside the others, so that it doesn't look smaller than they do. */
internal const val SQUARE = 1.24f
/** Six books or four groups per library page at normal Go 7 size. */
internal val CELL = 228.dp

enum class HomeTab(val title: String) { HOME("Home"), BOOKS("Books"), SERIES("Series"), AUTHORS("Authors"), GENRES("Genres"), COLLECTIONS("Collections") }

/** The same edition membership for a group cover, its detail page and the actions on that page. */
internal fun Library.browse(ui: ShelfUi, source: String?, branch: String?, where: Where, shelf: Shelf): List<LibraryBook> {
    val projected = if (ui.onScope == null) this else scoped(ui, branch)
    val selected = if (source == null && branch == null) projected.books.orEmpty() else projected.books.orEmpty().filter {
        val info = ui.filterEdition(it.bookId)
        (source == null || it.hasText && source == info.ebookSource || it.audio != null && source == info.audioSource) &&
            (ui.onScope != null || branch == null || branch == info.library)
    }
    // A downloaded local copy must still be available when its server counterpart is remote.
    val visible = if (selected === projected.books && where == Where.ANYWHERE) projected.titles else projected.copies.titles(where.of(selected))
    return shelf.of(visible)
}

private enum class Panel { CLOSED, FILTER, SOURCE, ORDER, ACTIVITY, NEW }

@Composable
fun HomeScreen(
    library: Library, settings: Settings, tab: HomeTab, shelf: Shelf, place: Where,
    actions: HomeActions, now: Long, folder: Boolean = false, online: Boolean = true,
    running: RunningAnalysis? = null, download: AudioDownload? = null,
    playerStrip: (@Composable () -> Unit)? = null,
    sourceState: MutableState<String?> = rememberSaveable { mutableStateOf(null) },
    branchState: MutableState<String?> = rememberSaveable { mutableStateOf(null) },
) = CompositionLocalProvider(LocalAudioOnly provides library.audioOnly) {
    val ui = LocalShelfUi.current
    val scope = if (tab == HomeTab.HOME) LibraryScope.ALL else ui.scope
    val scoped = remember(library, scope, ui.filterEdition) { library.scoped(ui.copy(scope = scope)) }
    val books = scoped.books.orEmpty()
    var panel by rememberSaveable { mutableStateOf(Panel.CLOSED) }
    var source by sourceState
    var branch by branchState
    val closed = { panel = Panel.CLOSED }
    fun browse(to: HomeTab) { closed(); actions.onTab(to) }
    val downloading = download?.let { d ->
        val book = books.firstOrNull { it.audio?.itemId == d.itemId && it.audio.onItsWay }
        book?.audio?.let { ShelfTask(book.title, downloadSummary(it, d, online)) { actions.onAudio(book.bookId) } }
    }
    val activity = buildList {
        running?.let {
            add(ShelfTask(it.title, "This device · ${it.analysis.summary()}") { actions.onAudio(it.analysis.target.bookId) })
        }
        downloading?.let(::add)
        addAll(ui.tasks)
    }
    val line = library.line
    val sync = syncText(line, now, library.audioOnly)
    val reconnect = if (line == SyncLine.SignInAgain) Glyph.RECONNECT else null
    val recover = when (line) {
        SyncLine.SignInAgain -> actions.onSignInAgain
        SyncLine.ChooseFolder -> actions.onChooseFolder
        else -> actions.onSync
    }
    val places = remember(books, library.audioOnly) { Where.choices(books, library.audioOnly) }
    val where = if (place in places) place else Where.ANYWHERE
    val state = rememberSaveableStateHolder()
    if (panel == Panel.NEW) {
        BackHandler(onBack = closed)
        NameScreen("New collection", "Create", "", library.collections.map { it.name }, closed, tidy = BookCollection::tidy) {
            closed()
            ui.onNewCollection?.invoke(it)
        }
        return@CompositionLocalProvider
    }
    Box(Modifier.fillMaxSize()) {
        BehindSheet(panel != Panel.CLOSED) {
            Column(Modifier.fillMaxSize()) {
                Masthead({ panel = Panel.ACTIVITY }, actions)
                if (books.isNotEmpty()) {
                    val task = when {
                        line !is SyncLine.UpToDate -> ShelfTask(sync, open = recover)
                        ui.publicationPending && ui.onUpload != null -> ShelfTask("Check last library change", open = ui.onUpload)
                        ui.onReview != null -> ShelfTask("Review changes", open = ui.onReview)
                        tab == HomeTab.HOME && activity.isNotEmpty() -> activity.first()
                        downloading != null -> downloading
                        ui.connectLabel == "Connect to Pagehound" -> ShelfTask(ui.connectLabel, open = ui.onConnect)
                        else -> null
                    }
                    if (task != null) Row(Modifier.fillMaxWidth().padding(horizontal = Dim.margin)
                        .heightIn(min = Dim.touch).clickable(role = Role.Button, onClick = task.open ?: { panel = Panel.ACTIVITY }),
                        verticalAlignment = Alignment.CenterVertically) {
                        TaskIcon(reconnect)
                        Label(listOfNotNull(task.title, task.detail).joinToString(" · "), Type.strong, Modifier.weight(1f), lines = 2)
                        GlyphMark(Glyph.FORWARD, 26.dp)
                    }
                }
                Box(Modifier.weight(1f)) {
                    state.SaveableStateProvider(tab.name) {
                        when {
                            tab == HomeTab.COLLECTIONS -> Column {
                                SectionBar("Collections", if (ui.onNewCollection != null) "New collection" else null, Glyph.PLUS) { panel = Panel.NEW }
                                ActiveLibraryScope()
                                if (scoped.collections.isEmpty()) Label("No collections yet", Type.quiet, Modifier.padding(horizontal = Dim.margin))
                                else FanGrid(scoped.collections, { it.name }, { it.books }, actions.onCollection) {
                                    books(it.books.size) + if (it.shared) " · Shared" else ""
                                }
                            }
                            books.isEmpty() && scope == LibraryScope.ALL -> Empty(line, folder, library.unreadable.size, library.audioOnly, actions)
                            tab == HomeTab.HOME -> HomeShelf(scoped, online, actions) {
                                ui.onScope?.invoke(LibraryScope.ALL)
                                source = null; branch = null
                                actions.onShelf(Shelf.ALL); actions.onPlace(Where.ANYWHERE); actions.onSort(BookSort.NEWEST)
                                browse(HomeTab.BOOKS)
                            }
                            else -> Column {
                                LibraryBar(tab, ui.scope != LibraryScope.ALL || source != null || branch != null || where != Where.ANYWHERE || shelf != Shelf.ALL,
                                    ::browse) { panel = Panel.FILTER }
                                val libraryBooks = library.browse(ui, source, branch, where, shelf)
                                val series = remember(libraryBooks, library.seriesSortNames) { SeriesRules.shelves(libraryBooks, library.seriesSortNames) }
                                val genres = remember(libraryBooks) { Shelves.genres(libraryBooks) }
                                val authors = remember(libraryBooks, series, library.photos) { Shelves.authors(libraryBooks, series, library.photos) }
                                when {
                                    libraryBooks.isEmpty() || tab == HomeTab.SERIES && series.isEmpty() || tab == HomeTab.GENRES && genres.isEmpty() ||
                                        tab == HomeTab.AUTHORS && authors.isEmpty() -> Box(Modifier.padding(horizontal = Dim.margin)) {
                                        TaskRow(ShelfTask("No matches", "Change filters") { panel = Panel.FILTER })
                                    }
                                    tab == HomeTab.SERIES -> SeriesGrid(series, actions.onSeries)
                                    tab == HomeTab.AUTHORS -> AuthorGrid(authors, actions.onAuthor)
                                    tab == HomeTab.GENRES -> FanGrid(genres, { it.name }, { it.books }, actions.onGenre) { books(it.books.size) }
                                    else -> BookGrid(remember(libraryBooks, settings.bookSort) { settings.bookSort.sort(libraryBooks) },
                                        listOf(shelf, where, source, branch, ui.scope, settings.bookSort), actions.onBook)
                                }
                            }
                        }
                    }
                }
                playerStrip?.invoke()
                DestinationBar(tab, ::browse)
            }
        }
        when (panel) {
            Panel.CLOSED, Panel.NEW -> Unit
            Panel.ACTIVITY -> PageSheet("Activity", closed) {
                TaskRow(
                    ShelfTask(sync, ui.lastSync, if (line == SyncLine.SignInAgain || line == SyncLine.ChooseFolder) recover else null),
                    glyph = reconnect,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!folder || ui.lastSync != null) SrButton("Sync now", actions.onSync, primary = true)
                    if (ui.onCheckFolder != null || folder) SrButton("Check folder", ui.onCheckFolder ?: actions.onSync)
                }
                ui.connectLabel?.let { TaskRow(ShelfTask(it, open = ui.onConnect)) }
                ui.onReview?.let { TaskRow(ShelfTask("Review changes", open = it)) }
                if (ui.pending > 0) Label(if (ui.pending == 1) "1 change pending" else "${ui.pending} changes pending", Type.strong, Modifier.padding(vertical = 10.dp))
                ui.privateUsage?.let { Label(it, Type.quiet, Modifier.padding(vertical = 12.dp)) }
                activity.forEach { TaskRow(it) }
            }
            Panel.ORDER -> PageSheet("Sort books", { panel = Panel.FILTER }) {
                BookSort.entries.forEach { PickRow(it, settings.bookSort, sortName(it), actions.onSort) }
                SrButton("Show results", closed, primary = true)
            }
            Panel.FILTER -> PageSheet("Filters", closed) {
                if (tab == HomeTab.BOOKS) TaskRow(ShelfTask("Sort books", sortName(settings.bookSort)) { panel = Panel.ORDER })
                ui.onScope?.let { select ->
                    for (view in LibraryScope.entries) PickRow(view, ui.scope, view.label) {
                        source = null
                        branch = null
                        select(it)
                    }
                }
                val editions = books.map { ui.filterEdition(it.bookId) }
                if (editions.any { it.library != null || it.ebookSource != null || it.audioSource != null })
                    TaskRow(ShelfTask("Source", listOfNotNull(source, branch).joinToString(" · ").ifBlank { "All sources" }) { panel = Panel.SOURCE })
                if (places.isNotEmpty()) {
                    Section("Availability and format")
                    places.forEach { PickRow(it, where, placeName(it), actions.onPlace) }
                }
                Section("Reading status")
                Shelf.entries.forEach { PickRow(it, shelf, when (it) { Shelf.ALL -> "All"; Shelf.UNREAD -> "Unread"; Shelf.READ -> "Read" }, actions.onShelf) }
                SrButton("Show results", closed, Modifier.padding(top = if (ui.onScope != null) 16.dp else 0.dp), primary = true)
            }
            Panel.SOURCE -> PageSheet("Source", { panel = Panel.FILTER }) {
                val editions = books.map { ui.filterEdition(it.bookId) }
                val sources = editions.flatMap { listOfNotNull(it.ebookSource, it.audioSource) }.distinct()
                val branches = editions.flatMap { info ->
                    if (ui.onScope == null) listOfNotNull(info.library)
                    else listOfNotNull(info.ebook, info.recording).filter { !it.isPrivate && ui.scope != LibraryScope.PRIVATE }.map { it.library }
                }.distinct()
                PickRow(null as String?, source, "All sources") { source = null; branch = null }
                sources.forEach { PickRow<String?>(it, source, it) { value -> source = value; branch = null } }
                if (branches.size > 1) {
                    Section("Library")
                    PickRow(null as String?, branch, "All libraries") { branch = null }
                    branches.forEach { PickRow<String?>(it, branch, it) { value -> branch = value } }
                }
                SrButton("Show results", closed, primary = true)
            }
        }
    }
}

@Composable
internal fun ActiveLibraryScope() {
    val ui = LocalShelfUi.current
    val select = ui.onScope ?: return
    if (ui.scope == LibraryScope.ALL) return
    Row(Modifier.fillMaxWidth().heightIn(min = Dim.touch)
        .clickable(role = Role.Button, onClickLabel = "Clear ${ui.scope.label} filter") { select(LibraryScope.ALL) }
        .padding(horizontal = Dim.margin), verticalAlignment = Alignment.CenterVertically) {
        Label(ui.scope.label, Type.strong, Modifier.weight(1f))
        GlyphMark(Glyph.CLOSE, 24.dp)
    }
}

@Composable
private fun Masthead(activity: () -> Unit, actions: HomeActions) = Column(Modifier.padding(horizontal = Dim.margin)) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Image(painterResource(R.drawable.portrait), null, Modifier.size(48.dp).clip(RoundedCornerShape(11.dp)),
            colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }))
        val upload = LocalShelfUi.current.onUpload
        val room = LocalConfiguration.current.screenWidthDp - if (upload != null) 56 else 0
        val wide = room >= 440
        if (wide || room >= 390 && LocalDensity.current.fontScale <= 1f)
            Label("Sniff Reader", if (wide) Type.book else Type.tile, Modifier.weight(1f).padding(start = 12.dp), lines = 1)
        else Spacer(Modifier.weight(1f))
        if (upload != null) GlyphButton(Glyph.PLUS, if (LocalShelfUi.current.publicationPending) "Check last library change" else "Upload book", upload)
        GlyphButton(Glyph.ACTIVITY, "Activity", activity)
        GlyphButton(Glyph.SEARCH, "Search", actions.onSearch)
        GlyphButton(Glyph.SETTINGS, "Settings", actions.onSettings)
    }
    Rule()
}

@Composable
private fun DestinationBar(tab: HomeTab, browse: (HomeTab) -> Unit) = Column(Modifier.padding(horizontal = Dim.margin)) {
    Rule()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val destinations = listOf(HomeTab.HOME to Glyph.HOME, HomeTab.BOOKS to Glyph.LIBRARY, HomeTab.COLLECTIONS to Glyph.COLLECTIONS)
        val names = destinations.map { (dest, _) -> if (dest == HomeTab.BOOKS) "Library" else dest.title }
        val showNames = labelSize(names).width <= maxWidth / destinations.size - 50.dp
        Row(Modifier.fillMaxWidth()) {
            for ((index, item) in destinations.withIndex()) {
                val (dest, glyph) = item
                val name = names[index]
                val selected = if (dest == HomeTab.BOOKS) tab != HomeTab.HOME && tab != HomeTab.COLLECTIONS else dest == tab
                Row(Modifier.weight(1f).heightIn(min = 68.dp).selectable(selected, role = Role.Tab) { browse(dest) }
                    .semantics { if (!showNames) contentDescription = name }.drawBehind {
                        if (selected) drawRect(Ink.Black, Offset(size.width*.25f, 0f), Size(size.width*.5f, 5.dp.toPx()))
                    }.padding(vertical = 8.dp), Arrangement.Center, Alignment.CenterVertically) {
                    GlyphMark(glyph, 26.dp)
                    if (showNames) Label(name, if (selected) Type.strong else Type.body, Modifier.padding(start = 8.dp), lines = 1)
                }
            }
        }
    }
}

/** Keep the visible outline slim while the entire 56 dp row responds to touch. */
@Composable
internal fun <T> PillTabs(
    views: List<T>, tab: T, title: (T) -> String, browse: (T) -> Unit, modifier: Modifier, across: Int,
    icon: ((T) -> Glyph)? = null, showNames: Boolean = true,
) {
    val scale = LocalDensity.current.fontScale
    val inset = when { icon != null || scale <= 1.2f -> 8.dp; scale <= 1.5f -> 4.dp; else -> 0.dp }
    Column(modifier) {
        for (row in views.chunked(across)) Box(Modifier.fillMaxWidth()) {
            Box(Modifier.matchParentSize().padding(vertical = inset)
                .border(Dim.stroke, Ink.Black, RoundedCornerShape(50)))
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                for (view in row) {
                    val selected = view == tab
                    Box(Modifier.weight(1f).selectable(selected, role = Role.Tab) { browse(view) }
                        .semantics { if (!showNames) contentDescription = title(view) }
                        .heightIn(min = Dim.touch).padding(vertical = inset + 4.dp)
                        .background(if (selected) Ink.Black else Ink.White, RoundedCornerShape(50)),
                        contentAlignment = Alignment.Center) {
                        val style = if (selected) Type.strong.copy(color = Ink.White) else Type.body
                        if (icon == null) Label(title(view), style, align = TextAlign.Center)
                        else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            GlyphMark(icon(view), 22.dp, style.color)
                            if (showNames) Label(title(view), style, lines = 1)
                        }
                    }
                }
            }
        }
    }
}

private val libraryIcons = mapOf(
    HomeTab.BOOKS to Glyph.VOLUME, HomeTab.AUTHORS to Glyph.AUTHOR,
    HomeTab.SERIES to Glyph.SERIES, HomeTab.GENRES to Glyph.GENRE,
)

/** Give the tab names priority over the redundant Library heading. */
@Composable
private fun LibraryBar(tab: HomeTab, filtered: Boolean, browse: (HomeTab) -> Unit, filters: () -> Unit) {
    val views = libraryIcons.keys.toList()
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = Dim.margin, vertical = 8.dp)) {
        val besideFilter = maxWidth - Dim.touch - 8.dp
        val oneRow = Dim.touch * views.size + 8.dp
        val inline = besideFilter >= oneRow
        val across = if (maxWidth >= oneRow) views.size else 2
        // Icon, gap and 4 dp on either side, plus the outline's outer padding.
        val label = labelSize(views.map { it.title })
        val named = (label.width + 22.dp + 6.dp + 8.dp) * across + 8.dp
        // Keep the outline level with Filters, including at large accessibility sizes.
        val lineFits = label.height <= Dim.touch - 24.dp
        val showNames = lineFits && named <= (if (inline) besideFilter else maxWidth)
        val heading = !inline || named + labelSize(listOf("Library"), Type.screen).width + 24.dp <= besideFilter
        @Composable fun choices(modifier: Modifier) {
            PillTabs(views, tab, { it.title }, browse, modifier, across, libraryIcons::getValue, showNames)
        }
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (heading) Label("Library", Type.screen, if (inline) Modifier.padding(end = 24.dp) else Modifier.weight(1f), lines = 1)
                if (inline) choices(Modifier.weight(1f))
                GlyphButton(if (filtered) Glyph.FILTER_ON else Glyph.FILTER, "Filters", filters,
                    Modifier.padding(start = 8.dp).drawBehind {
                        drawCircle(Ink.Black, 19.dp.toPx(), style = Stroke(Dim.stroke.toPx()))
                    })
            }
            if (!inline) choices(Modifier.fillMaxWidth().padding(top = 4.dp))
        }
    }
}

@Composable
private fun SectionBar(name: String, action: String?, glyph: Glyph, onTap: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = Dim.margin, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Label(name, Type.screen, Modifier.weight(1f), lines = 1)
        if (action != null) Row(Modifier.heightIn(min = Dim.touch).widthIn(min = Dim.touch)
            .clickable(role = Role.Button, onClick = onTap), verticalAlignment = Alignment.CenterVertically) {
            Label(action, Type.strong, Modifier.padding(end = 8.dp), lines = 2)
            GlyphMark(glyph, 24.dp)
        }
    }
}

@Composable
private fun HomeShelf(library: Library, online: Boolean, actions: HomeActions, newest: () -> Unit) =
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = Dim.margin)) {
        val books = library.titles
        val hero = remember(books) { Recency.hero(books) }
        val recent = remember(books, hero) { BookSort.NEWEST.sort(books).filterNot { it.bookId == hero?.bookId } }
        val count = if (maxWidth < 440.dp || LocalDensity.current.fontScale > 1.25f) 2 else 3
        val available = (maxHeight - when {
            hero == null -> 80.dp
            maxWidth < 512.dp -> 452.dp
            // The full-width mode row now sits below the art and title.
            hero.hasText && hero.audio != null -> 494.dp
            else -> 414.dp
        }).coerceIn(134.dp, 284.dp)
        PagedColumn {
            if (hero != null) {
                val current = hero.readingCopyId?.let { id -> library.books?.firstOrNull { it.bookId == id } } ?: hero
                LeadBook(hero, online, { actions.onBook(hero) },
                    { if (current.downloaded) actions.onRead(current) else actions.onBook(hero) },
                    { actions.onListen(hero) }, reading = current)
            }
            if (recent.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().withTheNext().drawBehind {
                    if (hero != null) drawRect(Ink.Black, size = Size(size.width, Dim.stroke.toPx()))
                }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Label("Recently added", Type.book, Modifier.weight(1f), lines = 2)
                    Row(Modifier.height(Dim.touch).clickable(role = Role.Button, onClick = newest), verticalAlignment = Alignment.CenterVertically) {
                        Label("See all", Type.strong)
                        GlyphMark(Glyph.FORWARD, 24.dp)
                    }
                }
                for (row in recent.take(if (hero == null) count * 2 else count).chunked(count))
                    Row(Modifier.fillMaxWidth().height(available)) {
                        for (book in row) Box(Modifier.weight(1f)) { Tile(book, actions.onBook) }
                        repeat(count - row.size) { Spacer(Modifier.weight(1f)) }
                    }
            }
        }
    }

@Composable
private fun SeriesGrid(shelves: List<SeriesShelf>, onSeries: (SeriesShelf) -> Unit) {
    val page = rememberSaveable { mutableIntStateOf(0) }
    PagedGrid(shelves, Across.SHELVES, CELL, page, Modifier.fillMaxSize().padding(horizontal = Dim.margin)) { SeriesTile(it, onSeries) }
}

@Composable
internal fun SeriesTile(shelf: SeriesShelf, onSeries: (SeriesShelf) -> Unit) {
    val next = shelf.next
    val number = next?.seriesIndex?.let { "Book ${SeriesRules.number(it)} next" }
    val ordered = listOfNotNull(next) + shelf.books.filter { it != next }
    val count = if (shelf.finishedCount == 0) books(shelf.books.size) else "${shelf.finishedCount} of ${shelf.books.size} finished"
    GroupTile(shelf.name, ordered, listOfNotNull(count, number).joinToString(", ")) { onSeries(shelf) }
}

@Composable
private fun <T> FanGrid(shelves: List<T>, name: (T) -> String, content: (T) -> List<LibraryBook>,
                        onOpen: (T) -> Unit, detail: (T) -> String) {
    val page = rememberSaveable { mutableIntStateOf(0) }
    PagedGrid(shelves, Across.SHELVES, CELL, page, Modifier.fillMaxSize().padding(horizontal = Dim.margin)) { shelf ->
        GroupTile(name(shelf), content(shelf), detail(shelf)) { onOpen(shelf) }
    }
}

@Composable
internal fun GroupTile(name: String, books: List<LibraryBook>, detail: String, single: LibraryBook? = null, onOpen: () -> Unit) =
    BoxWithConstraints(Modifier.fillMaxSize().clickable(role = Role.Button, onClick = onOpen).padding(horizontal = 6.dp)) {
        val text = with(LocalDensity.current) { (Type.tile.lineHeight.toDp() + Type.body.lineHeight.toDp()) } + 24.dp
        val width = minOf((maxHeight - text) / 1.65f, maxWidth * .44f).coerceAtLeast(0.dp)
        // Different editions can share the same jacket at different local paths.
        val display = books.distinctBy { it.coverPath ?: it.bookId }.distinctBy { it.title.trim().lowercase() }.take(3)
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (width >= 32.dp) Box(Modifier.size(width*2.25f, width*1.65f), Alignment.Center) {
                if (display.isEmpty()) Box(Modifier.size(width, width * 1.5f).border(Dim.stroke, Ink.Black), Alignment.Center) { GlyphMark(Glyph.COLLECTIONS, 36.dp) }
                if (single != null) BookCover(single, width, side = width * SQUARE)
                else for (i in display.indices.reversed()) {
                    val book = display[i]
                    val offset = when (i) { 1 -> -.48f; 2 -> .48f; else -> 0f }
                    val size = if (i == 0) width else width*.87f
                    Cover(book.coverPath, book.title, size, Modifier.offset(x = width * offset).rotate(22f * offset), square = !book.hasText, side = size * 1.18f)
                }
            }
            Label(name, Type.tile, lines = 1, align = TextAlign.Center)
            Label(detail, Type.quiet, lines = 1, align = TextAlign.Center)
        }
    }

@Composable
internal fun BookGrid(books: List<LibraryBook>, list: Any, onBook: (LibraryBook) -> Unit,
                      page: MutableIntState = rememberSaveable(list) { mutableIntStateOf(0) }, empty: String = "Nothing here.") {
    if (books.isEmpty()) { Label(empty, Type.quiet, Modifier.padding(Dim.margin)); return }
    PagedGrid(books, Across.BOOKS, cellHeight = CELL, page, Modifier.fillMaxSize().padding(horizontal = Dim.margin),
        onNeighbours = { near -> PreloadCovers(near.mapNotNull { it.coverPath }, BOOK_COVER) }) { Tile(it, onBook) }
}

@Composable
private fun Tile(book: LibraryBook, onBook: (LibraryBook) -> Unit) = BoxWithConstraints(
    Modifier.fillMaxSize().clickable(role = Role.Button) { onBook(book) }.padding(horizontal = 6.dp)) {
    val text = with(LocalDensity.current) { Type.tile.lineHeight.toDp() + Type.body.lineHeight.toDp() } + 16.dp
    val width = minOf((maxHeight - text) / 1.5f, maxWidth / SQUARE).coerceAtLeast(0.dp)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (width >= 32.dp) BookCover(book, width, side = width * SQUARE)
        Label(book.title, Type.tile, Modifier.padding(top = 4.dp), lines = 1, align = TextAlign.Center)
        Label(book.byline, Type.quiet, lines = 1, align = TextAlign.Center)
    }
}

fun placeName(place: Where) = when (place) {
    Where.ANYWHERE -> "Everything"
    Where.HERE -> "On this device"
    Where.ELSEWHERE -> "Not on this device"
    Where.AUDIO -> "Audiobooks"
}

fun sortName(sort: BookSort) = when (sort) {
    BookSort.RECENT -> "Recent"
    BookSort.NEWEST -> "Newest"
    BookSort.TITLE -> "Title"
    BookSort.AUTHOR -> "Author"
}

fun syncText(line: SyncLine, now: Long, audioOnly: Boolean = false): String = when (line) {
    SyncLine.Checking -> if (audioOnly) "Checking for audiobooks" else "Checking for new books"
    is SyncLine.Downloading -> "Downloading ${line.current} of ${line.total}"
    SyncLine.Offline -> if (audioOnly) "Offline" else "Offline · showing downloaded books"
    SyncLine.SignInAgain -> "Sign in again"
    SyncLine.NoSpace -> "Not enough space for new books"
    is SyncLine.SomeFailed -> if (line.count == 1) "1 book didn't download · tap to try again" else "${line.count} books didn't download · tap to try again"
    SyncLine.PlacesMissing -> "Couldn't get your place in every book · tap to try again"
    is SyncLine.UpToDate -> "Up to date · ${ago(now - line.at)}"
    SyncLine.NotYet -> if (audioOnly) "Tap to check for audiobooks" else "Tap to check for books"
    is SyncLine.Adding -> "Adding ${line.current} of ${line.total}"
    SyncLine.ChooseFolder -> "Choose your folder again"
    SyncLine.FolderUnreadable -> "Can't read your folder · showing your books"
    SyncLine.FolderPartly -> "Can't read all of your folder"
    SyncLine.FolderEmpty -> if (audioOnly) "No audiobooks in your folder" else "No EPUB books in your folder · showing your books"
}

private fun ago(ms: Long): String {
    val min = ms / 60_000
    return when {
        min < 1 -> "just now"
        min < 60 -> "$min min ago"
        min < 120 -> "1 hour ago"
        min < 24 * 60 -> "${min / 60} hours ago"
        min < 48 * 60 -> "yesterday"
        else -> "${min / (24 * 60)} days ago"
    }
}

fun seriesLine(book: LibraryBook): String? {
    val name = book.seriesName ?: return null
    return book.seriesIndex?.let { "Book ${SeriesRules.number(it)} · $name" } ?: name
}

/** Without a photo, one of their covers stands for the author. */
@Composable
private fun AuthorGrid(authors: List<AuthorShelf>, onAuthor: (AuthorShelf) -> Unit) {
    val page = rememberSaveable { mutableIntStateOf(0) }
    PagedGrid(authors, Across.SHELVES, cellHeight = CELL, page, Modifier.fillMaxSize().padding(horizontal = Dim.margin)) { a ->
        Column(Modifier.fillMaxSize().clickable(role = Role.Button) { onAuthor(a) }.padding(horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            val shown = a.books.minWith(Recency.opened)
            Box(Modifier.height(SERIES_COVER * 1.5f), contentAlignment = Alignment.Center) {
                if (a.photo != null) Portrait(a.photo, SERIES_COVER * 1.5f)
                else Cover(shown.coverPath, shown.title, SERIES_COVER, square = !shown.hasText)
            }
            Label(a.name, Type.tile, Modifier.padding(top = 8.dp), lines = 1, align = TextAlign.Center)
            Label(books(a.books.size) + if (a.finishedCount > 0) ", ${a.finishedCount} finished" else "", Type.quiet, lines = 1)
        }
    }
}

@Composable
private fun Empty(line: SyncLine, folder: Boolean, unreadable: Int, audioOnly: Boolean, actions: HomeActions) = Column(Modifier.fillMaxSize().padding(Dim.margin), Arrangement.Center, Alignment.CenterHorizontally) {
    val (title, help) = when (line) {
        SyncLine.Offline -> "Your library can't be reached" to "Check that Wi-Fi is on, then try again."
        SyncLine.SignInAgain -> "The server didn't accept your password" to "Sign in again to see your books."
        SyncLine.Checking, SyncLine.NotYet, is SyncLine.Adding -> "Getting your library" to "Your books will show up here."
        SyncLine.ChooseFolder -> "Your folder can't be found" to "It may have been moved or renamed. Choose it again to see your books."
        SyncLine.FolderUnreadable, SyncLine.FolderPartly -> "Your folder can't be read" to "If it's on an SD card, check that the card is in."
        SyncLine.NoSpace -> "Not enough space" to "Make some room on this device, then check again."
        is SyncLine.UpToDate, SyncLine.FolderEmpty -> if (audioOnly && line == SyncLine.FolderEmpty) "No audiobooks in this folder" to "Add MP3 or M4B files, then check again." else if (audioOnly) "No audiobooks yet" to "Audiobooks added to the server show up here by themselves." else if (!folder) "No books yet" to "Books added to the server show up here by themselves."
            else if (unreadable > 0) (if (unreadable == 1) "The EPUB file here can't be read" else "None of the $unreadable EPUB files here can be read") to "They may be copy-protected or damaged."
            else "No EPUB books in this folder" to "Put some in, then check again."
        else -> "No books yet" to "Books added to the server show up here by themselves."
    }
    Label(title, Type.book)
    Label(help, Type.quiet, Modifier.padding(top = 8.dp, bottom = 24.dp))
    when (line) {
        SyncLine.SignInAgain -> SrButton("Sign in again", actions.onSignInAgain, primary = true, glyph = Glyph.RECONNECT)
        SyncLine.ChooseFolder -> SrButton("Choose folder", actions.onChooseFolder, primary = true)
        SyncLine.Checking, is SyncLine.Adding -> {}
        else -> SrButton("Check again", actions.onSync, primary = true)
    }
}
