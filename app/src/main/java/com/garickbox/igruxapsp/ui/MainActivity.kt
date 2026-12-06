package com.garickbox.igruxapsp.ui

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.garickbox.igruxapsp.catalog.CatalogEntry
import com.garickbox.igruxapsp.catalog.GameCatalogClient
import com.garickbox.igruxapsp.core.BiosManager
import com.garickbox.igruxapsp.core.HardwareControllerConfig
import com.garickbox.igruxapsp.net.DiscoveredTvHost
import com.garickbox.igruxapsp.net.TvProjectionProtocol
import com.garickbox.igruxapsp.rom.RomEntry
import com.garickbox.igruxapsp.rom.RomRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "igruxa_psp_prefs"
        private const val KEY_LAST_TV_IP = "last_tv_ip"
        private const val KEY_LAST_TV_NAME = "last_tv_name"
        private const val KEY_LAST_TV_PORT = "last_tv_port"
    }

    private lateinit var repo: RomRepository
    private lateinit var gamepadStatusBadge: TextView
    private lateinit var biosStatusBtn: TextView
    private lateinit var tabLibrary: TextView
    private lateinit var tabCatalog: TextView
    private lateinit var tabTv: TextView

    private lateinit var librarySection: LinearLayout
    private lateinit var catalogSection: LinearLayout
    private lateinit var tvSection: LinearLayout

    private lateinit var libraryEmptyView: TextView
    private lateinit var libraryRecycler: RecyclerView
    private lateinit var catalogRecycler: RecyclerView
    private lateinit var catalogSourceText: TextView
    private lateinit var catalogSearchInput: EditText
    private lateinit var catalogProgressBox: LinearLayout
    private lateinit var catalogProgressBar: ProgressBar
    private lateinit var catalogProgressText: TextView

    private var activeTab = 0
    private var catalogFilter = "all"
    private var catalogEntries = listOf<CatalogEntry>()
    private var filterBtnAll: TextView? = null
    private var filterBtnGames: TextView? = null
    private var filterBtnBios: TextView? = null

    private var pendingMirrorTarget: Pair<RomEntry, DiscoveredTvHost>? = null

    private val pickRomLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val data = res.data ?: return@registerForActivityResult
            val uris = buildList {
                data.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) add(clip.getItemAt(i).uri)
                }
                data.data?.let { add(it) }
            }.distinct()
            if (uris.isNotEmpty()) importPickedUris(uris)
        }

    private val pickBiosLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri ?: return@registerForActivityResult
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) { BiosManager.importFromUri(this@MainActivity, uri) }
                refreshBiosBadge()
                res.onSuccess { msg ->
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(this@MainActivity, err.message ?: "Ошибка BIOS", Toast.LENGTH_LONG).show()
                }
            }
        }

    private val mirrorPermsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            val pending = pendingMirrorTarget ?: return@registerForActivityResult
            val audioOk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                (granted[Manifest.permission.RECORD_AUDIO] == true ||
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            if (audioOk) {
                requestMediaProjectionConsent()
            } else {
                pendingMirrorTarget = null
                Toast.makeText(this, "Запуск видео-стрима без захвата системного звука", Toast.LENGTH_SHORT).show()
                launchMirrorStream(pending.first, pending.second, Activity.RESULT_CANCELED, null)
            }
        }

    private val mediaProjectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val pending = pendingMirrorTarget ?: return@registerForActivityResult
            pendingMirrorTarget = null
            if (res.resultCode == Activity.RESULT_OK && res.data != null) {
                launchMirrorStream(pending.first, pending.second, res.resultCode, res.data)
            } else {
                Toast.makeText(this, "Звук оставлен на телефоне · Видео-стрим запущен", Toast.LENGTH_SHORT).show()
                launchMirrorStream(pending.first, pending.second, Activity.RESULT_CANCELED, null)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = RomRepository(this)
        setContentView(buildContentView())

        lifecycleScope.launch(Dispatchers.IO) {
            BiosManager.ensureBiosReady(this@MainActivity)
            withContext(Dispatchers.Main) { refreshBiosBadge() }
        }

        if (RetroHostHelper.isTelevisionDevice(this)) {
            selectTab(2)
        } else {
            selectTab(0)
        }
        refreshLibrary()
        loadCatalogAsync()
    }

    override fun onResume() {
        super.onResume()
        refreshHardwareBadge()
        refreshBiosBadge()
        refreshLibrary()
    }

    private fun buildContentView(): View {
        val isTv = RetroHostHelper.isTelevisionDevice(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(UiKit.BG_CHASSIS))
            val padH = UiKit.dp(context, if (isTv) 28 else 14)
            val padV = UiKit.dp(context, if (isTv) 18 else 12)
            setPadding(padH, padV, padH, padV)
        }

        // Top Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 10))
        }
        val brandCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brandCol.addView(TextView(this).apply {
            text = "IGRUXA PSP"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
        })
        brandCol.addView(TextView(this).apply {
            text = "PlayStation 1 · pcsx_rearmed · Auto BIOS · TV"
            textSize = 11f
            setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
        })
        header.addView(brandCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        gamepadStatusBadge = TextView(this).apply {
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(UiKit.dp(context, 9), UiKit.dp(context, 6), UiKit.dp(context, 9), UiKit.dp(context, 6))
            background = UiKit.makeKeyDrawable(context, UiKit.SURFACE_KEY_ALT, UiKit.BORDER_SUBTLE, 6)
        }
        header.addView(gamepadStatusBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = UiKit.dp(this@MainActivity, 6)
        })

        biosStatusBtn = UiKit.makeHardwareButton(
            this, "BIOS: ...",
            fillHex = "#15251E", strokeHex = UiKit.EMERALD, textHex = "#D1FAE5",
            textSizeSp = 11f, padH = 10, padV = 6
        ).apply { setOnClickListener { showBiosManagerDialog() } }
        header.addView(biosStatusBtn)
        root.addView(header)

        // Tabs
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, UiKit.dp(context, 10))
        }
        tabLibrary = UiKit.makeHardwareButton(this, "МОИ ИГРЫ", textSizeSp = 12f).apply {
            setOnClickListener { selectTab(0) }
        }
        tabCatalog = UiKit.makeHardwareButton(this, "КАТАЛОГ / GITHUB", textSizeSp = 12f).apply {
            setOnClickListener { selectTab(1) }
        }
        tabTv = UiKit.makeHardwareButton(this, "РЕЖИМ ТВ", textSizeSp = 12f).apply {
            setOnClickListener { selectTab(2) }
        }
        val gap = UiKit.dp(this, 6)
        tabs.addView(tabLibrary, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
        tabs.addView(tabCatalog, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
        tabs.addView(tabTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(tabs)

        // Library section
        librarySection = buildLibrarySection()
        catalogSection = buildCatalogSection()
        tvSection = buildTvSection()

        root.addView(librarySection, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(catalogSection, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(tvSection, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        return root
    }

    private fun buildLibrarySection(): LinearLayout {
        val sec = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, UiKit.dp(context, 8))
        }
        val gap = UiKit.dp(this, 6)
        actions.addView(
            UiKit.makeHardwareButton(this, "+ Файл / Архив", fillHex = "#172554", strokeHex = UiKit.PS_BLUE, textSizeSp = 12f).apply {
                setOnClickListener { launchRomPicker() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply { marginEnd = gap }
        )
        actions.addView(
            UiKit.makeHardwareButton(this, "+ По URL", fillHex = UiKit.SURFACE_KEY, strokeHex = UiKit.BORDER_ACTIVE, textSizeSp = 12f).apply {
                setOnClickListener { showUrlImportDialog() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap }
        )
        actions.addView(
            UiKit.makeHardwareButton(this, "BIOS", fillHex = "#132920", strokeHex = UiKit.EMERALD, textSizeSp = 12f).apply {
                setOnClickListener { showBiosManagerDialog() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f).apply { marginEnd = gap }
        )
        actions.addView(
            UiKit.makeHardwareButton(this, "Геймпад", fillHex = UiKit.SURFACE_KEY, strokeHex = UiKit.BORDER_SUBTLE, textSizeSp = 12f).apply {
                setOnClickListener { ControllerRemapDialog.show(this@MainActivity) }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f)
        )
        sec.addView(actions)

        libraryEmptyView = TextView(this).apply {
            text = "Пока нет PS1 игр.\n\nНажмите «+ Файл / Архив» и выберите .chd, .pbp, .cue+.bin, .iso или .zip (многодисковые игры объединяются в .m3u автоматически).\n\nЕсли нужен реальный BIOS, откройте «BIOS» — или играйте сразу на встроенном HLE."
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
            background = UiKit.makeCardDrawable(this@MainActivity, accentHex = UiKit.PS_INDIGO)
            setPadding(UiKit.dp(context, 18), UiKit.dp(context, 24), UiKit.dp(context, 18), UiKit.dp(context, 24))
        }
        sec.addView(libraryEmptyView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        libraryRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
        }
        sec.addView(libraryRecycler, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return sec
    }

    private fun buildCatalogSection(): LinearLayout {
        val sec = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 6))
        }
        catalogSourceText = TextView(this).apply {
            text = "GitHub: ${GameCatalogClient.getCustomRepo(this@MainActivity)}"
            textSize = 11f
            setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
        }
        topRow.addView(catalogSourceText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topRow.addView(
            UiKit.makeHardwareButton(this, "Свой GitHub / URL", textSizeSp = 11f, padH = 10, padV = 6).apply {
                setOnClickListener { showCustomRepoDialog() }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(this@MainActivity, 6)
            }
        )
        topRow.addView(
            UiKit.makeHardwareButton(this, "Обновить", textSizeSp = 11f, padH = 10, padV = 6).apply {
                setOnClickListener { loadCatalogAsync() }
            }
        )
        sec.addView(topRow)

        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 8))
        }
        val gap = UiKit.dp(this, 6)
        filterBtnAll = UiKit.makeHardwareButton(this, "Все", textSizeSp = 11f, padH = 10, padV = 6).apply {
            setOnClickListener { catalogFilter = "all"; renderCatalog() }
        }
        filterBtnGames = UiKit.makeHardwareButton(this, "Игры", textSizeSp = 11f, padH = 10, padV = 6).apply {
            setOnClickListener { catalogFilter = "game"; renderCatalog() }
        }
        filterBtnBios = UiKit.makeHardwareButton(this, "BIOS", textSizeSp = 11f, padH = 10, padV = 6).apply {
            setOnClickListener { catalogFilter = "bios"; renderCatalog() }
        }
        filterRow.addView(filterBtnAll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap })
        filterRow.addView(filterBtnGames, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap })
        filterRow.addView(filterBtnBios, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap })

        catalogSearchInput = EditText(this).apply {
            hint = "Поиск игры..."
            setHintTextColor(Color.parseColor(UiKit.TEXT_MUTED))
            setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
            textSize = 12f
            isSingleLine = true
            background = UiKit.makeKeyDrawable(this@MainActivity, UiKit.SURFACE_KEY_ALT, UiKit.BORDER_SUBTLE, 6)
            setPadding(UiKit.dp(context, 10), UiKit.dp(context, 6), UiKit.dp(context, 10), UiKit.dp(context, 6))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { renderCatalog() }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }
        filterRow.addView(catalogSearchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        sec.addView(filterRow)

        catalogProgressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = UiKit.makeCardDrawable(this@MainActivity, accentHex = UiKit.PS_BLUE)
            setPadding(UiKit.dp(context, 12), UiKit.dp(context, 10), UiKit.dp(context, 12), UiKit.dp(context, 10))
        }
        catalogProgressText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
        }
        catalogProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
        }
        catalogProgressBox.addView(catalogProgressText)
        catalogProgressBox.addView(catalogProgressBar)
        sec.addView(catalogProgressBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = UiKit.dp(this@MainActivity, 8)
        })

        catalogRecycler = RecyclerView(this).apply { layoutManager = LinearLayoutManager(this@MainActivity) }
        sec.addView(catalogRecycler, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return sec
    }

    private fun buildTvSection(): LinearLayout {
        val sec = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, UiKit.dp(context, 6), 0, 0)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.makeCardDrawable(this@MainActivity, accentHex = UiKit.PS_INDIGO)
            setPadding(UiKit.dp(context, 16), UiKit.dp(context, 16), UiKit.dp(context, 16), UiKit.dp(context, 16))
        }
        card.addView(TextView(this).apply {
            text = "Телефон-Сервер → ТВ-Экран (60 FPS)"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
        })
        card.addView(TextView(this).apply {
            text = "• Режим «Стрим с телефона (60 FPS) ★»: вся эмуляция PS1 идёт в фоне на мощном телефоне (даже на зарядке с OLED чёрным экраном), геймпад цепляется к телефону с <1 мс лагом, а ТВ работает просто как лёгкий H.264 экран + звук!\n" +
                "• Режим «Перенос ROM на ТВ»: копирует образ, сохранения и BIOS на телевизор для автономной игры.\n\n" +
                "На телевизоре откройте IGRUXA_PSP и нажмите кнопку ниже:"
            textSize = 13f
            setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
            setPadding(0, UiKit.dp(context, 8), 0, UiKit.dp(context, 14))
        })
        card.addView(
            UiKit.makeHardwareButton(
                this,
                "ОТКРЫТЬ ТВ-ПРИЁМНИК (Стрим / ROM)",
                fillHex = "#1E1B4B",
                strokeHex = UiKit.PS_INDIGO,
                textSizeSp = 14f,
                padV = 13
            ).apply {
                setOnClickListener { startActivity(Intent(this@MainActivity, TvReceiverActivity::class.java)) }
            }
        )
        sec.addView(card)
        return sec
    }

    private fun selectTab(idx: Int) {
        activeTab = idx
        librarySection.visibility = if (idx == 0) View.VISIBLE else View.GONE
        catalogSection.visibility = if (idx == 1) View.VISIBLE else View.GONE
        tvSection.visibility = if (idx == 2) View.VISIBLE else View.GONE

        UiKit.styleHardwareButton(tabLibrary, idx == 0, "#172554", UiKit.PS_BLUE)
        UiKit.styleHardwareButton(tabCatalog, idx == 1, "#172554", UiKit.PS_BLUE)
        UiKit.styleHardwareButton(tabTv, idx == 2, "#1E1B4B", UiKit.PS_INDIGO)
    }

    private fun refreshHardwareBadge() {
        val count = HardwareControllerConfig.countConnectedGamepads()
        val name = HardwareControllerConfig.getPrimaryGamepadName()
        if (count > 0) {
            gamepadStatusBadge.text = "PAD ✓ (${name?.take(14) ?: count})"
            gamepadStatusBadge.setTextColor(Color.parseColor(UiKit.EMERALD))
        } else {
            gamepadStatusBadge.text = "Сенсор"
            gamepadStatusBadge.setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
        }
    }

    private fun refreshBiosBadge() {
        val status = BiosManager.getStatus(this)
        biosStatusBtn.text = status.shortLabel()
        val activeReal = status.hasRealBios && !status.preferHle
        UiKit.styleHardwareButton(
            biosStatusBtn,
            selected = activeReal,
            accentFill = "#113325",
            accentStroke = UiKit.EMERALD,
            accentText = "#D1FAE5",
            idleFill = "#241D10",
            idleStroke = UiKit.AMBER,
            idleText = "#FDE68A"
        )
    }

    private fun launchRomPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        pickRomLauncher.launch(intent)
    }

    private fun importPickedUris(uris: List<Uri>) {
        Toast.makeText(this, "Импорт файлов PS1...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { repo.importFromUris(uris) }
            refreshBiosBadge()
            refreshLibrary()
            res.onSuccess { rom ->
                Toast.makeText(this@MainActivity, "Добавлено: ${rom.title}", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, err.message ?: "Ошибка импорта", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshLibrary() {
        val items = repo.listRoms()
        libraryEmptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        libraryRecycler.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        libraryRecycler.adapter = RomAdapter(items)
    }

    private fun loadCatalogAsync() {
        val current = GameCatalogClient.getCustomRepo(this)
        catalogSourceText.text = if ("gameroms.ru" in current.lowercase()) {
            "Синхронизация с GameROMs.ru..."
        } else {
            "Загрузка: $current..."
        }
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { GameCatalogClient.loadCatalog(this@MainActivity) }
            catalogSourceText.text = "${res.sourceLabel} · ${res.items.size} поз."
            catalogEntries = res.items
            renderCatalog()
        }
    }

    private fun renderCatalog() {
        filterBtnAll?.let { UiKit.styleHardwareButton(it, catalogFilter == "all", "#172554", UiKit.PS_BLUE) }
        filterBtnGames?.let { UiKit.styleHardwareButton(it, catalogFilter == "game", "#172554", UiKit.PS_BLUE) }
        filterBtnBios?.let { UiKit.styleHardwareButton(it, catalogFilter == "bios", "#113325", UiKit.EMERALD) }

        val q = catalogSearchInput.text?.toString()?.trim()?.lowercase().orEmpty()
        val filtered = catalogEntries.filter { item ->
            (catalogFilter == "all" || item.category == catalogFilter) &&
                (q.isBlank() || item.title.lowercase().contains(q) || item.fileName.lowercase().contains(q))
        }
        catalogRecycler.adapter = CatalogAdapter(filtered)
    }

    private fun downloadCatalogItem(entry: CatalogEntry) {
        catalogProgressBox.visibility = View.VISIBLE
        catalogProgressBar.progress = 0
        catalogProgressText.text = "Скачивание ${entry.title}..."
        lifecycleScope.launch {
            val dlRes = withContext(Dispatchers.IO) {
                GameCatalogClient.downloadFileToTemp(this@MainActivity, entry.downloadUrl, entry.fileName) { read, total ->
                    runOnUiThread {
                        val mb = read / (1024 * 1024)
                        val pct = if (total > 0) ((read * 100) / total).toInt().coerceIn(0, 100) else 0
                        catalogProgressBar.progress = pct
                        catalogProgressText.text = if (total > 0) {
                            "${entry.title}: $pct% ($mb / ${total / (1024 * 1024)} МБ)"
                        } else {
                            "${entry.title}: $mb МБ"
                        }
                    }
                }
            }
            dlRes.onFailure { err ->
                catalogProgressBox.visibility = View.GONE
                Toast.makeText(this@MainActivity, err.message ?: "Ошибка скачивания", Toast.LENGTH_LONG).show()
            }.onSuccess { (tmpFile, resolvedName) ->
                if (entry.category == "bios") {
                    val biosRes = withContext(Dispatchers.IO) {
                        val r = BiosManager.installFromFile(this@MainActivity, tmpFile)
                        tmpFile.delete()
                        r
                    }
                    catalogProgressBox.visibility = View.GONE
                    refreshBiosBadge()
                    biosRes.onSuccess { Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show() }
                        .onFailure { Toast.makeText(this@MainActivity, it.message ?: "Ошибка BIOS", Toast.LENGTH_LONG).show() }
                } else {
                    catalogProgressText.text = "Распаковка ${entry.title} (${entry.sizeLabel()}) и настройка .cue..."
                    val impRes = withContext(Dispatchers.IO) {
                        val r = repo.importLocalFile(tmpFile, resolvedName, entry.title)
                        tmpFile.delete()
                        r
                    }
                    catalogProgressBox.visibility = View.GONE
                    refreshBiosBadge()
                    refreshLibrary()
                    impRes.onSuccess { rom ->
                        Toast.makeText(this@MainActivity, "Готово: ${rom.title}", Toast.LENGTH_SHORT).show()
                        selectTab(0)
                    }.onFailure { err ->
                        Toast.makeText(this@MainActivity, err.message ?: "Ошибка импорта", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun showBiosManagerDialog() {
        val status = BiosManager.getStatus(this)
        val fileList = if (status.files.isEmpty()) {
            "Внешний BIOS не установлен (работает встроенный HLE)"
        } else {
            "Активные файлы в system/: ${status.files.joinToString(", ")}"
        }
        val opts = listOf(
            RetroHostHelper.DarkMenuOption(
                label = "Авто-поиск BIOS (Download / система)",
                subtitle = "Проверить память и привязать scph5501/5500/5502 автоматически",
                accentHex = UiKit.EMERALD
            ) {
                lifecycleScope.launch {
                    val s = withContext(Dispatchers.IO) { BiosManager.ensureBiosReady(this@MainActivity) }
                    refreshBiosBadge()
                    Toast.makeText(
                        this@MainActivity,
                        s.lastAutoMessage ?: if (s.hasRealBios) "Найдены: ${s.files.joinToString()}" else "Не найдены (HLE активен)",
                        Toast.LENGTH_LONG
                    ).show()
                }
            },
            RetroHostHelper.DarkMenuOption(
                label = "Выбрать BIOS файл (.bin / .zip)",
                subtitle = "Автоматически определит регион, MD5 и распакует архив в system/",
                accentHex = UiKit.PS_BLUE
            ) {
                pickBiosLauncher.launch(arrayOf("*/*"))
            },
            RetroHostHelper.DarkMenuOption(
                label = "Скачать BIOS по прямой ссылке URL",
                subtitle = "Укажите .bin или .zip URL — скачается и установится сам",
                accentHex = UiKit.PS_INDIGO
            ) {
                showInputDialog(
                    title = "URL файла PS1 BIOS (.bin или .zip)",
                    initialValue = BiosManager.getCustomBiosUrl(this),
                    hint = "https://.../scph5501.bin или bios.zip"
                ) { url ->
                    Toast.makeText(this, "Загрузка BIOS...", Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch {
                        val r = withContext(Dispatchers.IO) { BiosManager.downloadBiosFromUrl(this@MainActivity, url) }
                        refreshBiosBadge()
                        r.onSuccess { Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show() }
                            .onFailure { Toast.makeText(this@MainActivity, it.message ?: "Ошибка URL", Toast.LENGTH_LONG).show() }
                    }
                }
            },
            RetroHostHelper.DarkMenuOption(
                label = if (status.preferHle) "Режим: Принудительный HLE ✓" else "Включить встроенный HLE BIOS",
                subtitle = "Запуск игр без сторонних BIOS-файлов",
                selected = status.preferHle
            ) {
                BiosManager.setPreferHle(this, !status.preferHle)
                refreshBiosBadge()
            },
            RetroHostHelper.DarkMenuOption(
                label = "Удалить внешние файлы BIOS",
                subtitle = "Оставить только встроенный HLE",
                accentHex = UiKit.CORAL_RED
            ) {
                BiosManager.clearCustomBios(this)
                refreshBiosBadge()
                Toast.makeText(this, "Очищено", Toast.LENGTH_SHORT).show()
            }
        )
        RetroHostHelper.showDarkActionDialog(
            context = this,
            title = "Авто-настройка BIOS (PS1 / PSX)",
            subtitle = fileList,
            accentHex = UiKit.EMERALD,
            options = opts
        )
    }

    private fun showUrlImportDialog() {
        showInputDialog(
            title = "Скачать игру PS1 по прямой ссылке",
            initialValue = "",
            hint = "https://.../game.chd (.pbp / .zip / .iso)"
        ) { url ->
            val name = url.substringAfterLast('/').substringBefore('?').ifBlank { "game.chd" }
            selectTab(1)
            downloadCatalogItem(
                CatalogEntry(
                    id = "url_${System.currentTimeMillis()}",
                    title = RomRepository.cleanTitle(name),
                    category = "game",
                    fileName = name,
                    downloadUrl = url,
                    sizeBytes = 0L,
                    genre = "URL",
                    description = url
                )
            )
        }
    }

    private fun showCustomRepoDialog() {
        val current = GameCatalogClient.getCustomRepo(this)
        RetroHostHelper.showDarkActionDialog(
            context = this,
            title = "Источник каталога PS1",
            subtitle = "Сейчас: $current",
            accentHex = UiKit.PS_BLUE,
            options = listOf(
                RetroHostHelper.DarkMenuOption(
                    label = "IGRUXA_PSP (GitHub + 28 игр RUS)",
                    subtitle = "Мгновенная загрузка каталога GameROMs.ru + GitHub Releases",
                    accentHex = UiKit.EMERALD,
                    selected = current == GameCatalogClient.DEFAULT_REPO
                ) {
                    GameCatalogClient.setCustomRepo(this, GameCatalogClient.DEFAULT_REPO)
                    loadCatalogAsync()
                },
                RetroHostHelper.DarkMenuOption(
                    label = "GameROMs.ru (PS1 Live с сайта)",
                    subtitle = "Живой парсинг https://gameroms.ru/platforms/ps1",
                    accentHex = UiKit.PS_INDIGO,
                    selected = "gameroms.ru" in current.lowercase()
                ) {
                    GameCatalogClient.setCustomRepo(this, GameCatalogClient.GAMEROMS_PS1_URL)
                    loadCatalogAsync()
                },
                RetroHostHelper.DarkMenuOption(
                    label = "Указать свой GitHub / URL games.json",
                    subtitle = "Например: owner/repo или https://.../games.json"
                ) {
                    showInputDialog(
                        title = "Репозиторий GitHub или URL games.json",
                        initialValue = current,
                        hint = "Garickbox/IGRUXA_PSP или https://.../games.json"
                    ) { value ->
                        GameCatalogClient.setCustomRepo(this, value)
                        loadCatalogAsync()
                    }
                }
            )
        )
    }

    private fun showInputDialog(
        title: String,
        initialValue: String,
        hint: String,
        onConfirm: (String) -> Unit
    ) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.makeCardDrawable(this@MainActivity, accentHex = UiKit.PS_BLUE)
            setPadding(UiKit.dp(context, 16), UiKit.dp(context, 14), UiKit.dp(context, 16), UiKit.dp(context, 14))
        }
        box.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
            setPadding(0, 0, 0, UiKit.dp(context, 8))
        })
        val edit = EditText(this).apply {
            setText(initialValue)
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setHintTextColor(Color.parseColor(UiKit.TEXT_MUTED))
            setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
            background = UiKit.makeKeyDrawable(this@MainActivity, UiKit.SURFACE_KEY_ALT, UiKit.BORDER_ACTIVE)
            setPadding(UiKit.dp(context, 12), UiKit.dp(context, 10), UiKit.dp(context, 12), UiKit.dp(context, 10))
        }
        box.addView(edit)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiKit.dp(context, 12), 0, 0)
        }
        row.addView(
            UiKit.makeHardwareButton(this, "Отмена", UiKit.SURFACE_KEY_ALT, UiKit.BORDER_SUBTLE, UiKit.TEXT_MUTED).apply {
                setOnClickListener { dialog.dismiss() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = UiKit.dp(this@MainActivity, 8) }
        )
        row.addView(
            UiKit.makeHardwareButton(this, "Применить", "#172554", UiKit.PS_BLUE).apply {
                setOnClickListener {
                    val v = edit.text?.toString()?.trim().orEmpty()
                    dialog.dismiss()
                    if (v.isNotEmpty()) onConfirm(v)
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        box.addView(row)
        dialog.setContentView(box)
        val w = (resources.displayMetrics.widthPixels * 0.9f).toInt().coerceAtMost(UiKit.dp(this, 480))
        dialog.window?.setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
    }

    private fun startLocalGame(rom: RomEntry) {
        val dm = getSystemService(DisplayManager::class.java)
        val hasExt = dm?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            ?.any { it.isValid && it.displayId != Display.DEFAULT_DISPLAY } == true
        if (hasExt) {
            Toast.makeText(this, "Обнаружен HDMI-экран: проекция PS1 активна", Toast.LENGTH_SHORT).show()
        }
        startActivity(
            Intent(this, EmulationActivity::class.java).apply {
                putExtra(EmulationActivity.EXTRA_ROM_ID, rom.id)
            }
        )
    }

    private fun saveLastTvHost(host: DiscoveredTvHost) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_TV_IP, host.address)
            .putString(KEY_LAST_TV_NAME, host.name)
            .putInt(KEY_LAST_TV_PORT, host.tcpPort)
            .apply()
    }

    private fun getLastTvHost(): DiscoveredTvHost? {
        val sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ip = sp.getString(KEY_LAST_TV_IP, null)?.takeIf { it.isNotBlank() } ?: return null
        val name = sp.getString(KEY_LAST_TV_NAME, "Android TV") ?: "Android TV"
        val port = sp.getInt(KEY_LAST_TV_PORT, TvProjectionProtocol.TCP_GAME_PORT)
        return DiscoveredTvHost(name, ip, port)
    }

    private fun startCastToTvFlow(rom: RomEntry) {
        Toast.makeText(this, "Поиск ТВ в Wi-Fi сети...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val hosts = withContext(Dispatchers.IO) { TvProjectionProtocol.discoverTvHostsUdp() }
            val opts = mutableListOf<RetroHostHelper.DarkMenuOption>()
            val seenIps = hashSetOf<String>()
            for (h in hosts) {
                seenIps.add(h.address)
                opts.add(
                    RetroHostHelper.DarkMenuOption(
                        label = "${h.name} (${h.address})",
                        subtitle = "Найден по Wi-Fi · Выбрать режим трансляции",
                        accentHex = UiKit.EMERALD
                    ) {
                        chooseTvModeForHost(rom, h)
                    }
                )
            }
            getLastTvHost()?.let { saved ->
                if (saved.address !in seenIps) {
                    opts.add(
                        RetroHostHelper.DarkMenuOption(
                            label = "Последний ТВ: ${saved.name} (${saved.address})",
                            subtitle = "Быстрое подключение без повторного ввода IP",
                            accentHex = UiKit.PS_INDIGO
                        ) {
                            chooseTvModeForHost(rom, saved)
                        }
                    )
                }
            }
            opts.add(
                RetroHostHelper.DarkMenuOption(
                    label = "Ввести IP телевизора вручную",
                    subtitle = "Если роутер блокирует broadcast-поиск",
                    accentHex = UiKit.PS_BLUE
                ) {
                    showInputDialog(
                        "IP-адрес Android TV",
                        getLastTvHost()?.address.orEmpty(),
                        "192.168.1.50"
                    ) { ip ->
                        chooseTvModeForHost(rom, DiscoveredTvHost("Android TV", ip))
                    }
                }
            )
            RetroHostHelper.showDarkActionDialog(
                context = this@MainActivity,
                title = "Отправить «${rom.title}» на ТВ",
                subtitle = if (hosts.isEmpty()) "Откройте «ТВ-Приёмник» на телевизоре" else "Найдено ТВ: ${hosts.size}",
                accentHex = UiKit.PS_INDIGO,
                options = opts
            )
        }
    }

    private fun chooseTvModeForHost(rom: RomEntry, host: DiscoveredTvHost) {
        saveLastTvHost(host)
        val opts = listOf(
            RetroHostHelper.DarkMenuOption(
                label = "Стрим с телефона на ТВ (60 FPS) ★",
                subtitle = "Игра идёт в фоне на телефоне · Геймпад на телефоне · Минимум пинга и 0 нагрузки на ТВ",
                accentHex = UiKit.EMERALD
            ) {
                chooseMirrorAudioMode(rom, host)
            },
            RetroHostHelper.DarkMenuOption(
                label = "Перенести ROM на ТВ (Играть на ТВ)",
                subtitle = "Передать образ ${rom.formattedSize()} + сохранения + BIOS, а телефон сделать Wi-Fi геймпадом",
                accentHex = UiKit.PS_BLUE
            ) {
                launchTvRemote(rom, host)
            }
        )
        RetroHostHelper.showDarkActionDialog(
            context = this,
            title = "Режим для ${host.name}",
            subtitle = "IP: ${host.address}",
            accentHex = UiKit.PS_INDIGO,
            options = opts
        )
    }

    private fun chooseMirrorAudioMode(rom: RomEntry, host: DiscoveredTvHost) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            launchMirrorStream(rom, host, Activity.RESULT_CANCELED, null)
            return
        }
        val opts = listOf(
            RetroHostHelper.DarkMenuOption(
                label = "Видео 60 FPS + Звук на ТВ ★",
                subtitle = "Передаст и картинку, и звук PS1 на динамики ТВ (запросит системное разрешение захвата звука)",
                accentHex = UiKit.EMERALD
            ) {
                startMirrorWithAudioConsent(rom, host)
            },
            RetroHostHelper.DarkMenuOption(
                label = "Только видео 60 FPS (без диалогов)",
                subtitle = "Мгновенный старт · Звук остаётся на телефоне или Bluetooth-наушниках",
                accentHex = UiKit.PS_BLUE
            ) {
                launchMirrorStream(rom, host, Activity.RESULT_CANCELED, null)
            }
        )
        RetroHostHelper.showDarkActionDialog(
            context = this,
            title = "Звук при трансляции PS1",
            subtitle = "Геймпад и вся эмуляция останутся на телефоне",
            accentHex = UiKit.PS_INDIGO,
            options = opts
        )
    }

    private fun startMirrorWithAudioConsent(rom: RomEntry, host: DiscoveredTvHost) {
        pendingMirrorTarget = rom to host
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            mirrorPermsLauncher.launch(needed.toTypedArray())
        } else {
            requestMediaProjectionConsent()
        }
    }

    private fun requestMediaProjectionConsent() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        if (mpm == null) {
            val pending = pendingMirrorTarget ?: return
            pendingMirrorTarget = null
            launchMirrorStream(pending.first, pending.second, Activity.RESULT_CANCELED, null)
            return
        }
        mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun launchMirrorStream(
        rom: RomEntry,
        host: DiscoveredTvHost,
        projCode: Int,
        projData: Intent?
    ) {
        startActivity(
            Intent(this, TvMirrorControllerActivity::class.java).apply {
                putExtra(TvMirrorControllerActivity.EXTRA_ROM_ID, rom.id)
                putExtra(TvMirrorControllerActivity.EXTRA_HOST_IP, host.address)
                putExtra(TvMirrorControllerActivity.EXTRA_HOST_PORT, host.tcpPort)
                putExtra(TvMirrorControllerActivity.EXTRA_HOST_NAME, host.name)
                putExtra(TvMirrorControllerActivity.EXTRA_PROJ_CODE, projCode)
                if (projData != null) {
                    putExtra(TvMirrorControllerActivity.EXTRA_PROJ_DATA, projData)
                }
            }
        )
    }

    private fun launchTvRemote(rom: RomEntry, host: DiscoveredTvHost) {
        startActivity(
            Intent(this, TvRemoteControllerActivity::class.java).apply {
                putExtra(TvRemoteControllerActivity.EXTRA_ROM_ID, rom.id)
                putExtra(TvRemoteControllerActivity.EXTRA_HOST_IP, host.address)
                putExtra(TvRemoteControllerActivity.EXTRA_HOST_PORT, host.tcpPort)
                putExtra(TvRemoteControllerActivity.EXTRA_HOST_NAME, host.name)
            }
        )
    }

    private inner class RomAdapter(private val items: List<RomEntry>) : RecyclerView.Adapter<RomAdapter.VH>() {
        inner class VH(
            val card: LinearLayout,
            val title: TextView,
            val meta: TextView,
            val playBtn: TextView,
            val tvBtn: TextView,
            val delBtn: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = UiKit.makeCardDrawable(ctx, accentHex = UiKit.PS_BLUE)
                setPadding(UiKit.dp(ctx, 14), UiKit.dp(ctx, 12), UiKit.dp(ctx, 14), UiKit.dp(ctx, 12))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(ctx, 8)
                }
            }
            val title = TextView(ctx).apply {
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
            }
            val meta = TextView(ctx).apply {
                textSize = 11f
                setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
                setPadding(0, UiKit.dp(ctx, 2), 0, UiKit.dp(ctx, 10))
            }
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            val gap = UiKit.dp(ctx, 6)
            val playBtn = UiKit.makeHardwareButton(ctx, "ИГРАТЬ", "#172554", UiKit.PS_BLUE, textSizeSp = 12f)
            val tvBtn = UiKit.makeHardwareButton(ctx, "НА ТВ", "#1E1B4B", UiKit.PS_INDIGO, textSizeSp = 12f)
            val delBtn = UiKit.makeHardwareButton(ctx, "✕", UiKit.SURFACE_KEY_ALT, UiKit.BORDER_SUBTLE, UiKit.CORAL_RED, textSizeSp = 12f, padH = 12)
            row.addView(playBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f).apply { marginEnd = gap })
            row.addView(tvBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
            row.addView(delBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            card.addView(title)
            card.addView(meta)
            card.addView(row)
            return VH(card, title, meta, playBtn, tvBtn, delBtn)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: VH, pos: Int) {
            val item = items[pos]
            h.title.text = item.title
            val discText = if (item.discCount > 1) "${item.discCount} дисков (.m3u)" else "1 диск"
            h.meta.text = "PS1 · ${item.formattedSize()} · $discText"
            h.playBtn.setOnClickListener { startLocalGame(item) }
            h.tvBtn.setOnClickListener { startCastToTvFlow(item) }
            h.delBtn.setOnClickListener {
                repo.deleteRom(item.id)
                refreshLibrary()
            }
        }
    }

    private inner class CatalogAdapter(private val items: List<CatalogEntry>) : RecyclerView.Adapter<CatalogAdapter.VH>() {
        inner class VH(val card: LinearLayout, val title: TextView, val meta: TextView, val dlBtn: TextView) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiKit.makeCardDrawable(ctx, accentHex = UiKit.EMERALD)
                setPadding(UiKit.dp(ctx, 14), UiKit.dp(ctx, 12), UiKit.dp(ctx, 14), UiKit.dp(ctx, 12))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(ctx, 8)
                }
            }
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val title = TextView(ctx).apply {
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
            }
            val meta = TextView(ctx).apply {
                textSize = 11f
                setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
                setPadding(0, UiKit.dp(ctx, 2), 0, 0)
            }
            col.addView(title)
            col.addView(meta)
            val dlBtn = UiKit.makeHardwareButton(ctx, "Скачать", "#113325", UiKit.EMERALD, textSizeSp = 12f)
            card.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = UiKit.dp(ctx, 10) })
            card.addView(dlBtn)
            return VH(card, title, meta, dlBtn)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: VH, pos: Int) {
            val item = items[pos]
            h.title.text = item.title
            h.meta.text = "${item.genre} · ${item.sizeLabel()} · ${item.description}"
            h.dlBtn.setOnClickListener { downloadCatalogItem(item) }
        }
    }
}
