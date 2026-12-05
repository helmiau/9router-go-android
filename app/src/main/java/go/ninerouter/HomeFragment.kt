package go.ninerouter.app
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.lifecycle.lifecycleScope
import java.util.Locale
import kotlinx.coroutines.launch
import org.json.JSONObject
/**
 * The app's first screen.
 *
 * The dashboard used to be the entry point, which meant every cold start put a
 * WebView in front of an operator and asked it to load a server that had not
 * booted yet: a spinner, then a connection error they could do nothing about.
 * This screen replaces it. It names the app, reports whether the gateway is
 * actually up, and offers the two things an operator reaches for - the
 * dashboard (the bottom tab now, not a button), and the settings that decide
 * whether the dashboard can load.
 *
 * It owns no gateway state: the foreground service does, and this screen only
 * reads [GatewayService.isRunning] and starts the service when asked to. That is
 * why there is no Run button here - pressing one that already did its job is
 * worse than not having it, and the service keeps the gateway up whether or not
 * this screen is ever opened again.
 *
 * A fragment rather than an activity because the app's two halves - this one
 * and the dashboard's WebView - are tabs of one host, and a tab that is its own
 * activity is a tab that loses its state every time the operator switches away
 * and back.
 */
class HomeFragment : Fragment() {

    private companion object {
        /** How often the address save re-checks the gateway. */
        const val SAVE_POLL_INTERVAL_MS = 700L
        /** How long the loading state may last before it gives up and repaints. */
        const val SAVE_TIMEOUT_MS = 30_000L
        /** Per-attempt connect budget for the readiness dial. */
        const val SAVE_PROBE_TIMEOUT_MS = 400
    }
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var runButton: Button
    private lateinit var stopButton: Button
    private lateinit var statusUptime: TextView
    private lateinit var addressCount: TextView
    /**
     * The host-telemetry reader, and the views it paints.
     *
     * The views are three rows inside the diagnostics card rather than the
     * card's own TextViews, because the row layout is shared with the system
     * rows above it and building them in code keeps one row shape for both.
     */
    private lateinit var telemetry: TelemetrySection
    private lateinit var telemetryList: LinearLayout
    /**
     * The Guardrails card's containers: the policy rows, their count and
     * empty note, and the audit-log rows with their own empty note.
     *
     * Views rather than a section object because every row is plain text
     * from a read that must succeed before a row exists — nothing here
     * answers a tap, so there is no control state to carry.
     */
    private lateinit var guardrailPoliciesList: LinearLayout
    private lateinit var guardrailPoliciesEmpty: TextView
    private lateinit var guardrailPoliciesCount: TextView
    private lateinit var guardrailLogsList: LinearLayout
    private lateinit var guardrailLogsEmpty: TextView

    /**
     * The headroom proxy card: its rows, its three verbs, and its log preview.
     *
     * Views rather than a section object, because nothing here is written by
     * the operator - the rows are rebuilt from one gateway answer and the only
     * actions are three requests to that same gateway.
     */
    private lateinit var headroomList: LinearLayout
    private lateinit var headroomLog: TextView
    private lateinit var headroomStart: Button
    private lateinit var headroomStop: Button
    private lateinit var headroomRestart: Button
    private lateinit var modelHealth: ModelHealthSection

    /**
     * Reads the publisher's state straight from the gateway, for the address
     * rows on this screen's own card.
     *
     * The tunnel card that owns the connectors' controls lives on Settings, so
     * Home cannot ask it for status - a screen that borrowed another screen's
     * object would be down whenever Settings had never been opened. Reading the
     * gateway is what keeps this card correct on a cold start.
     */
    private val tunnelApi by lazy { TunnelApiClient(requireContext()) }

    private lateinit var addressList: LinearLayout
    /** The CLI Tools card's row list; chips are rows in [addConfigRow]'s style. */
    private lateinit var cliToolsList: LinearLayout
    /**
     * The Active Configuration card's three parts: the always-visible rows,
     * the disclosure row that opens the second tier, and the rows it opens.
     *
     * Views rather than a section object, because a card that is read-only
     * does not need the editors/initials machinery [DashboardSettingsSection]
     * exists for - here nothing is written, so the only thing to carry is
     * where to paint.
     */
    private lateinit var configList: LinearLayout
    private lateinit var configBody: View
    private lateinit var configChevron: ImageView

    /**
     * Whether the operator opened the configuration card.
     *
     * Kept because the rows are rebuilt on every settings read, and a rebuild
     * that closed what the operator just opened would undo their only action
     * here. The rebuild happens on resume and on the running edge, so without
     * this the fold would snap shut while the gateway was being watched.
     */
    private var configOpen = false
    /**
     * The vault's last answer, kept so the configuration card's rebuild keeps
     * the vault rows.
     *
     * [renderActiveConfig] repaints that list from scratch on every settings
     * read, so a row drawn separately would be wiped by the next read and come
     * back only on the one after it. `null` is "the vault was never read" and
     * draws no row — an unanswered read is not an unlocked vault.
     */
    private var vault: VaultStatus? = null
    /**
     * The last settings answer, kept so a vault read can repaint the card it
     * belongs to.
     *
     * The two reads land independently, and the vault answer is useless until
     * it is on the card beside the rows it explains. Repainting from the cached
     * settings rather than re-reading them keeps one rebuild path and avoids a
     * second request per vault answer.
     */
    private var cachedSettings: DashboardSettings? = null
    /**
     * The status poller, kept as a field so [onPause] can interrupt it.
     *
     * A Thread cannot be restarted once interrupted, so [startPoller] replaces
     * this reference rather than reusing it - the old thread is already dead by
     * the time [onResume] runs again.
     */
    private var poller: Thread? = null
    /**
     * The running flag as of the last [applyStatus].
     *
     * Kept so the System rows can be re-read on the stopped→running edge. They
     * are fetched from the gateway, and [onViewCreated] runs before the gateway
     * has been started, so the first read always failed and painted "System
     * state unreadable" - a message nothing later overwrote, because no other
     * code path filled those rows again.
     */
    private var lastAlive: Boolean? = null
    /** When the last opportunistic Tailscale probe ran; see [applyStatus]. */
    /** The row set last drawn, so the poll does not re-inflate identical rows. */
    private var lastAddressSignature: String? = null

    /**
     * When the address card last spent its two publisher reads, and the hosts
     * those reads were for.
     *
     * The poller calls [applyStatus] once a second; the publisher rows change
     * only when a connector starts or stops, so a read per tick would be two
     * gateway requests per second for values that are almost always identical.
     */
    private var lastAddressReadAt = 0L
    private var lastAddressHosts: String? = null
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = inflater.inflate(R.layout.fragment_home, container, false)
        statusDot = view.findViewById(R.id.status_dot)
        statusText = view.findViewById(R.id.status_text)
        runButton = view.findViewById(R.id.button_run)
        stopButton = view.findViewById(R.id.button_stop)
        statusUptime = view.findViewById(R.id.status_uptime)
        addressCount = view.findViewById(R.id.address_count)
        // Run and Stop mirror the status card above them, so the operator never
        // reads "running" next to a Run button that says otherwise. One button
        // carries both verbs: "Run" when the gateway is down, "Restart" once
        // it is up. The label is what tells the two apart, which means the
        // click has to read the same status the label was drawn from rather
        // than assume - a stale label would stop the gateway when the operator
        // read Restart.
        runButton.setOnClickListener {
            if (GatewayService.isRunning()) {
                GatewayService.restart(requireContext())
            } else {
                GatewayService.start(requireContext())
            }
        }
        stopButton.setOnClickListener {
            GatewayService.stop(requireContext())
        }
        addressList = view.findViewById(R.id.address_list)
        cliToolsList = view.findViewById(R.id.cli_tools_list)
        configList = view.findViewById(R.id.active_config_list)
        configBody = view.findViewById(R.id.active_config_body)
        configChevron = view.findViewById(R.id.active_config_chevron)
        // The heading is the card's only disclosure: one tap opens or closes
        // every row and the shortcut at once. It is the only place on this card
        // where the operator changes what is on screen, so it carries no state
        // of its own beyond which way it points.
        view.findViewById<View>(R.id.active_config_header).setOnClickListener {
            configOpen = configBody.visibility == View.GONE
            configBody.visibility = if (configOpen) View.VISIBLE else View.GONE
            // The chevron points where the content will go. Two images rather
            // than one rotated: a rotated vector still measures as its
            // unrotated box on a row laid out by gravity.
            configChevron.setImageResource(
                if (configOpen) R.drawable.ic_arrow_upward else R.drawable.ic_keyboard_arrow_down,
            )
        }
        // The shortcut. Not a new navigation path: the host owns which screen
        // is on and which drawer row is checked, so this only asks it to show
        // the one screen that can edit what this card reports.
        view.findViewById<View>(R.id.active_config_settings).apply {
            // isClickable is set here rather than left to the row's selectable
            // background: that background is the ripple, and a ripple that
            // fires without the view itself answering a tap is a row that
            // lights up and does nothing.
            isClickable = true
            setOnClickListener {
                (activity as? AppHostActivity)?.showAppScreen(AppHostActivity.AppScreen.SETTINGS)
            }
        }
        telemetryList = view.findViewById(R.id.telemetry_list)
        guardrailPoliciesList = view.findViewById(R.id.guardrails_policies_list)
        guardrailPoliciesEmpty = view.findViewById(R.id.guardrails_policies_empty)
        guardrailPoliciesCount = view.findViewById(R.id.guardrails_policies_count)
        guardrailLogsList = view.findViewById(R.id.guardrails_logs_list)
        guardrailLogsEmpty = view.findViewById(R.id.guardrails_logs_empty)
        // Telemetry is posted back to the main thread because it is read on
        // the poller's thread: the reads themselves are two small /proc
        // files, but the rows they fill are views.
        telemetry = TelemetrySection(requireContext()) { sample ->
            view?.post {
                // Same guard as [applyStatus], same reason: the poller's
                // thread may queue this post just before onPause interrupts it,
                // and the post then runs against a view whose context is gone.
                if (!isAdded) return@post
                telemetry.render(
                    sample,
                    telemetryList,
                    R.string.telemetry_rss,
                    R.string.telemetry_cpu,
                    R.string.telemetry_pid,
                )
            }
        }
        // The three static rows sit below the three live ones: they describe
        // the binary the gateway is running, and a row that changes every
        // second above a row that never changes would read as though the
        // static ones were broken. The live rows are added first so the
        // poller's upsert finds them rather than appending below.
        addSystemRow(telemetryList, getString(R.string.telemetry_rss), TELEMETRY_DASH)
        addSystemRow(telemetryList, getString(R.string.telemetry_cpu), TELEMETRY_DASH)
        addSystemRow(telemetryList, getString(R.string.telemetry_pid), TELEMETRY_DASH)
        // The gateway's version is not here: [loadSystemStats] carries it as
        // "Gateway version" in the system list below, and two rows in one card
        // stating the same number under two labels is a fact the operator has
        // to reconcile rather than read.
        addSystemRow(telemetryList, getString(R.string.telemetry_sqlite), "modernc.org/sqlite")
        addSystemRow(telemetryList, getString(R.string.telemetry_abi), telemetry.abi())
        // The headroom card's rows are built on every read, so the views it
        // writes into are the only things found here.
        headroomList = view.findViewById(R.id.headroom_list)
        headroomLog = view.findViewById(R.id.headroom_log)
        headroomStart = view.findViewById(R.id.button_headroom_start)
        headroomStop = view.findViewById(R.id.button_headroom_stop)
        headroomRestart = view.findViewById(R.id.button_headroom_restart)
        headroomStart.setOnClickListener { headroomAction(HeadroomAction.START) }
        headroomStop.setOnClickListener { headroomAction(HeadroomAction.STOP) }
        headroomRestart.setOnClickListener { headroomAction(HeadroomAction.RESTART) }
        modelHealth = ModelHealthSection(
            requireContext(),
            viewLifecycleOwner.lifecycleScope,
            view.findViewById(R.id.model_health_card),
        )
        return view
    }

    /**
     * Reads the System section once the view exists.
     *
     * Not from onCreateView: loadSystemStats reaches the view it fills through
     * requireView(), and the fragment's view property is not set until
     * onCreateView has returned - calling it there threw
     * IllegalStateException on every cold start.
     */
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        loadSystemStats()
        loadApiKeys()
        loadUsage()
        loadProxyPools()
        loadGuardrails()
        // One read, on the same edge the settings card uses: the vault answer
        // only moves when the gateway restarts with a different master key.
        loadVaultStatus()
        loadCombos()
        loadPlans()
        loadHeadroom()
        modelHealth.start()
        loadCliTools()
        requireView().findViewById<com.google.android.material.button.MaterialButton>(
            R.id.api_keys_create,
        ).setOnClickListener { askCreateApiKey() }
        requireView().findViewById<com.google.android.material.button.MaterialButton>(
            R.id.combos_create,
        ).setOnClickListener { askCreateCombo() }
    }

    private fun humanBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = listOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble() / 1024
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        val rounded = if (value < 10) String.format(Locale.US, "%.1f", value) else String.format(Locale.US, "%.0f", value)
        return "$rounded ${units[unit]}"
    }

    /** One label/value pair, both plain text - no row here is actionable. */
    private fun addSystemRow(list: LinearLayout, label: String, value: String) {
        val row = TextView(requireContext()).apply {
            text = getString(R.string.system_row_format, label, value)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(0, pad / 2, 0, pad / 2)
        }
        list.addView(row)
    }

    /**
     * One configuration row: the setting's name on the left, its value in a
     * rounded pill on the right.
     *
     * Two halves rather than one string, because a row that reads
     * "Dashboard login: On" puts the value wherever the label happens to end -
     * so a long label pushes "On" off to a ragged edge and a short one leaves
     * it near the middle. The operator scanning the card for what is off looks
     * down one column, not along a row of sentences.
     *
     * A [Boolean] value becomes a coloured pill; anything else (a version, a
     * label, a number) is set as plain monospace text on the right, because
     * colouring a strategy name would claim a state the word does not have.
     * `null` is "Unset", which is deliberately not coloured either: the gateway
     * has not told us, and a green or grey pill would guess.
     */
    private fun addConfigRow(
        list: LinearLayout,
        label: String,
        value: Any?,
        onText: Int = R.string.active_config_on,
        offText: Int = R.string.active_config_off,
        unknownText: Int = R.string.active_config_unset,
    ) {
        val density = resources.displayMetrics.density
        fun px(value: Int) = (value * density).toInt()
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = px(40)
        }
        row.addView(TextView(requireContext()).apply {
            text = label
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val view = when (value) {
            is Boolean -> pill(value, onText, offText, unknownText)
            null -> pill(null, onText, offText, unknownText)
            else -> TextView(requireContext()).apply {
                text = value.toString()
                typeface = android.graphics.Typeface.MONOSPACE
                setTextIsSelectable(true)
            }
        }
        row.addView(view)
        list.addView(row)
    }

    /**
     * The chip. On is the success green, Off is the muted grey, and
     * an unknown value takes Off's shape with Off's colour - see [addConfigRow].
     *
     * The three labels are parameters so the card around it names its own
     * states: the configuration rows say On/Off/Unset, the CLI tool rows say
     * Installed/Not installed/Unknown, and the colours stay the same because
     * the pair (green, grey) is the design system's, not a row's.
     */
    private fun pill(
        value: Boolean?,
        onText: Int = R.string.active_config_on,
        offText: Int = R.string.active_config_off,
        unknownText: Int = R.string.active_config_unset,
    ): TextView {
        val on = value == true
        return TextView(requireContext()).apply {
            text = when (value) {
                true -> getString(onText)
                false -> getString(offText)
                null -> getString(unknownText)
            }
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
            setTextColor(
                if (value == null) {
                    com.google.android.material.color.MaterialColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                    )
                } else {
                    androidx.core.content.ContextCompat.getColor(
                        context,
                        if (on) R.color.config_pill_on_text else R.color.config_pill_off_text,
                    )
                },
            )
            background = androidx.core.content.ContextCompat.getDrawable(
                context,
                if (on) R.drawable.bg_config_pill_on else R.drawable.bg_config_pill_off,
            )
            val padH = (10 * resources.displayMetrics.density).toInt()
            val padV = (3 * resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padH, padV)
        }
    }

    /**
     * Fills the gateway's own numbers into the System card.
     *
     * The two version rows come from BuildConfig and are added synchronously -
     * they are the answer to "what am I reporting against" and must be on
     * screen before any network result, because that is the question asked
     * when the network is what is broken. The three database numbers are absent
     * until the gateway answers: a dash for a database that has not been read
     * yet reads as a zero, and a row that is simply not there reads as a row
     * that is still loading.
     */
    private fun loadSystemStats() {
        val list = requireView().findViewById<LinearLayout>(R.id.system_list)
        list.removeAllViews()
        // One row, not two. The app's version *is* the gateway's — versionName is
        // derived from the gateway tag so the updater's compare and the version
        // the APK reports are the same string — so an "App version" row beside
        // a "Gateway version" row shows the same value twice under two labels,
        // which is the duplication this row exists to avoid. `VERSION_NAME` is
        // read rather than `GATEWAY_VERSION` so the label still matches the
        // number if the two are ever allowed to diverge.
        addSystemRow(list, getString(R.string.system_gateway_version), BuildConfig.VERSION_NAME)
        val api = ApiClient(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val stats = api.get("api/settings/database/stats")
            // Detached while the request was in flight: every line below
            // reaches for the context or the view, and requireContext() on
            // a detached fragment throws on the main thread.
            if (view == null) return@launch
            when (stats) {
                is ApiClient.Result.Ok -> {
                    val body = stats.body
                    // The gateway reports the size in bytes, not as a
                    // preformatted string; formatting it here keeps the row
                    // readable without asking the operator to divide by 1024.
                    val bytes = body.optLong("databaseSizeBytes", -1L)
                    addSystemRow(
                        list,
                        getString(R.string.system_db_size),
                        if (bytes >= 0) humanBytes(bytes) else "-",
                    )
                    addSystemRow(
                        list,
                        getString(R.string.system_usage_rows),
                        body.opt("usageHistoryCount")?.toString() ?: "-",
                    )
                    // "Connections" was reading a field this route never
                    // returned, so the row was a permanent dash. The count the
                    // route actually reports is the request-detail rows.
                    addSystemRow(
                        list,
                        getString(R.string.system_request_rows),
                        body.opt("requestDetailsCount")?.toString() ?: "-",
                    )
                }
                // The gateway's own words are kept for a refusal: "the database
                // is being pruned" is the operator's next step and no reworded
                // version of it is shorter.
                is ApiClient.Result.Unauthorized ->
                    addSystemRow(list, getString(R.string.system_unreadable), getString(R.string.system_unauthorized))
                is ApiClient.Result.Refused ->
                    addSystemRow(list, getString(R.string.system_unreadable), stats.message)
                is ApiClient.Result.Unreachable ->
                    addSystemRow(list, getString(R.string.system_unreadable), stats.reason)
            }
        }
    }

    /**
     * Reads the headroom proxy's state and the tail of its install log.
     *
     * Two reads, because the gateway keeps them apart: `/api/headroom/status`
     * for the process, and the extras route with `log=1` for the log. Both are
     * loopback reads of this device's own gateway and both ride the edge the
     * other cards use, so a cold start spends nothing trying to answer.
     *
     * A failure to read the status is not a failure to read the log, and the
     * reverse: the two are independent, so each one is painted from its own
     * answer rather than the card going blank because the other half failed.
     */
    private fun loadHeadroom() {
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val status = when (val read = api.headroomStatus()) {
                is ApiClient.Result.Ok -> HeadroomStatus.from(read.body)
                else -> null
            }
            val log = (api.headroomLog() as? ApiClient.Result.Ok)
                ?.body
                ?.let { installLogOf(it) }
                .orEmpty()
            // Detached while both requests were in flight: the render reaches
            // for the context, and a detached fragment has none.
            if (view == null) return@launch
            renderHeadroom(status)
            renderHeadroomLog(log)
        }
    }

    /**
     * Paints the headroom card from the status the gateway answered.
     *
     * A null status is the gateway that did not answer, which is the state the
     * operator is most likely to be looking at this card in: the row says so,
     * and the verbs that would ask it for something are disabled rather than
     * failing one tap at a time.
     *
     * The rows are rebuilt rather than updated in place, because which rows
     * exist depends on the answer - a stopped proxy has no pid - and a row
     * left over from the previous read states a value the gateway no longer
     * holds. That is also why the row read in a test is the row the gateway's
     * own answer produces.
     */
    internal fun renderHeadroom(status: HeadroomStatus?) {
        headroomList.removeAllViews()
        if (status == null) {
            addSystemRow(
                headroomList,
                getString(R.string.headroom_state),
                getString(R.string.headroom_unreachable),
            )
            headroomStart.isEnabled = false
            headroomStop.isEnabled = false
            headroomRestart.isEnabled = false
            return
        }
        addSystemRow(
            headroomList,
            getString(R.string.headroom_state),
            getString(
                when (HeadroomStatus.stateOf(status)) {
                    HeadroomState.RUNNING -> R.string.headroom_state_running
                    HeadroomState.STOPPED -> R.string.headroom_state_stopped
                    HeadroomState.NOT_INSTALLED -> R.string.headroom_state_not_installed
                },
            ),
        )
        status.version?.let {
            addSystemRow(headroomList, getString(R.string.headroom_version), it)
        }
        status.pid?.let {
            addSystemRow(headroomList, getString(R.string.headroom_pid), it.toString())
        }
        if (status.url.isNotEmpty()) {
            addSystemRow(headroomList, getString(R.string.headroom_url), status.url)
        }
        // Start is the one verb the gateway refuses by precondition: it answers
        // EXTERNAL_PROXY for a non-loopback URL, because a proxy it cannot
        // supervise is one the operator starts themselves. The state row still
        // reports such a proxy, which is why only the verb is disabled.
        headroomStart.isEnabled = status.canStart
    }

    /**
     * The install log's tail. An empty answer is not an error: the gateway
     * writes an empty string for a proxy that has never been installed, so the
     * preview says there is no log rather than showing nothing.
     */
    private fun renderHeadroomLog(log: String) {
        headroomLog.text = log.ifEmpty { getString(R.string.headroom_log_empty) }
    }

    /**
     * Sends one headroom verb, then re-reads the card on the answer.
     *
     * The re-read is the confirmation, and it is not cosmetic: the gateway's
     * start answers a pid, not a state, so "Running" painted from a fresh
     * status read is the only thing on this card that reports what the verb
     * actually did. The failure path keeps the gateway's own reason, because a
     * headroom refusal is one of a small set (`NOT_INSTALLED`, `NO_PYTHON`,
     * `EXTERNAL_PROXY`) and the operator's next step is in that word.
     */
    private fun headroomAction(action: HeadroomAction) {
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val result = when (action) {
                HeadroomAction.START -> api.headroomStart()
                HeadroomAction.STOP -> api.headroomStop()
                HeadroomAction.RESTART -> api.headroomRestart()
            }
            if (view == null) return@launch
            // Stop on a proxy that was not running is a 409 the gateway writes
            // as `not_running`; that is an answer about state, not a failure to
            // act, so it repaints like a success rather than reporting an error.
            if (result !is ApiClient.Result.Ok) {
                val reason = (result as? ApiClient.Result.Refused)?.message
                if (reason != "not_running") {
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.headroom_action_failed) + ": " + reason,
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            loadHeadroom()
        }
    }

    /**
     * Reads the gateway's settings and reports the ones that decide what this
     * screen shows.
     *
     * One request, on the same edge the System rows use: the card only answers
     * a question about a gateway that is up, so a read on a cold start would
     * spend a request to fail. When the answer fails the row set is emptied
     * rather than left stale - a card claiming "Require login: on" after the
     * gateway restarted with it turned off is the exact drift the card exists
     * to prevent.
     */
    private fun loadActiveConfig() {
        val api = ApiClient(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val result = api.get(DashboardSettings.PATH)
            if (view == null) return@launch
            val settings = when (result) {
                is ApiClient.Result.Ok -> DashboardSettings.parse(result.body)
                is ApiClient.Result.Unauthorized -> null
                is ApiClient.Result.Refused -> null
                is ApiClient.Result.Unreachable -> null
            }
            // Cached so a later vault answer can repaint the card without a
            // second settings read — see [cachedSettings].
            cachedSettings = settings
            // The read is a round trip, and the operator may have navigated
            // away while it was in flight: painting the card then writes to a
            // fragment whose context is gone. The value is still kept, so a
            // later resume's render shows it rather than a stale empty card.
            if (!isAdded) return@launch
            renderActiveConfig(GatewayConfig(requireContext()), settings)
        }
    }

    /**
     * Reads the credential vault's status and repaints the configuration card.
     *
     * One request on the same lifecycleScope every other card read uses, with
     * the same two guards: a detached view (the round trip outlived the
     * fragment) and a detached fragment. A null answer — the gateway is down or
     * refused — leaves [vault] at its previous value rather than guessing an
     * unlocked vault from a request that never landed.
     *
     * Nothing here is logged. The status route answers with a flag and two
     * counts and no secret, but AGENTS.md §4.5 forbids logging a vault field
     * regardless, so the answer goes to the card or nowhere.
     */
    private fun loadVaultStatus() {
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val status = api.vaultStatus() ?: return@launch
            if (view == null) return@launch
            vault = status
            if (!isAdded) return@launch
            renderActiveConfig(GatewayConfig(requireContext()), cachedSettings)
        }
    }

    /**
     * The two vault rows: whether sealing is armed, then the migration's
     * health.
     *
     * Locked/unlocked is the gateway's own `enabled` flag, and the health line
     * is the plaintext count — the number that says whether a rotate is still
     * owed. Both are read-only: the rotate action takes a master key, and a
     * companion app is the wrong surface for typing one (the dashboard owns
     * that, §4.7's "supervisor, not a second implementation").
     */
    private fun addVaultRows(list: LinearLayout, status: VaultStatus) {
        addConfigRow(
            list,
            getString(R.string.active_config_vault),
            if (status.enabled) {
                getString(R.string.active_config_vault_locked)
            } else {
                getString(R.string.active_config_vault_unlocked)
            },
        )
        addConfigRow(
            list,
            getString(R.string.active_config_vault_health),
            if (status.plaintextCount == 0) {
                getString(R.string.active_config_vault_all_sealed)
            } else {
                getString(
                    R.string.active_config_vault_awaiting,
                    status.plaintextCount,
                    status.sealedCount + status.plaintextCount,
                )
            },
        )
    }

    /**
     * Paints the configuration card.
     *
     * One list behind one disclosure, rebuilt rather than updated in place
     * because the row count differs per answer: one request may carry a
     * fallback strategy and the next may not, and a row left over from the
     * previous answer would state a value the gateway no longer sends.
     *
     * The fold's state is [configOpen], not a property of this paint: a rebuild
     * happens on every settings read, and closing the card here would undo the
     * operator's only action on it.
     */
    private fun renderActiveConfig(config: GatewayConfig, settings: DashboardSettings?) {
        configList.removeAllViews()
        if (settings == null) {
            // The gateway could not be read, so the rows that come from it say
            // "Unset" rather than disappearing: an operator looking at Home
            // while the gateway is down is the operator most likely to ask "why
            // can I not log in", and a card that went blank would answer
            // nothing. The rows the gateway does not carry - the permission, the
            // remembered login, where the data lives - are still exact.
            configBody.visibility = if (configOpen) View.VISIBLE else View.GONE
            addConfigRow(
                configList,
                getString(R.string.active_config_dashboard_login),
                getString(R.string.active_config_unset),
            )
            addConfigRow(
                configList,
                getString(R.string.active_config_api_key_required),
                getString(R.string.active_config_unset),
            )
            addConfigRow(
                configList,
                getString(R.string.active_config_battery),
                batteryExempt(),
            )
            addConfigRow(
                configList,
                getString(R.string.active_config_auto_login),
                DashboardPasswordStore(requireContext()).autoLogin,
            )
            addConfigRow(
                configList,
                getString(R.string.active_config_data_location),
                DataDirStore(requireContext()).active()?.displayLabel()
                    ?: getString(R.string.active_config_unset),
            )
            return
        }
        // --- Always visible: what decides who can reach the gateway -------
        addConfigRow(configList, getString(R.string.active_config_dashboard_login), settings.requireLogin)
        addConfigRow(configList, getString(R.string.active_config_api_key_required), settings.requireApiKey)
        // ssoType names the single sign-on provider when one is configured;
        // the issuer URL and the client ID are the dashboard's to show, not a
        // status row's.
        settings.ssoType?.takeIf { it.isNotBlank() }?.let {
            addConfigRow(configList, getString(R.string.active_config_auth_mode), it)
        }
        // The exposure the tunnel produces, without repeating the addresses the
        // endpoints card already lists: whether the connector runs, and whether
        // the dashboard goes through it.
        val tunnelLabel = when (config.tunnel) {
            GatewayConfig.TUNNEL_CLOUDFLARE -> getString(R.string.active_config_tunnel_cloudflare)
            else -> getString(R.string.active_config_tunnel_none)
        }
        addConfigRow(configList, getString(R.string.active_config_tunnel), tunnelLabel)
        settings.tunnelDashboardAccess?.let {
            addConfigRow(configList, getString(R.string.active_config_tunnel_dashboard), it)
        }
        // --- Always visible: what this gateway remembers -----------------
        val retention = settings.retentionDays
            ?: settings.usageHistoryRetentionDays
            ?: settings.maxRequestRecords
        addConfigRow(
            configList,
            getString(R.string.active_config_retention),
            if (retention != null) getString(R.string.active_config_retention_days, retention) else getString(R.string.active_config_unset),
        )
        settings.semanticCacheEnabled?.let {
            addConfigRow(configList, getString(R.string.active_config_semantic_cache), it)
        }
        // Battery exemption, because "why does the gateway die overnight" is
        // the fourth question about the service running at all and its answer
        // is a system permission this app cannot see the operator set.
        addConfigRow(
            configList,
            getString(R.string.active_config_battery),
            batteryExempt(),
        )
        // The dashboard's own stored credential, not whether one exists: a
        // remembered password is why the dashboard opens without asking, and
        // that is invisible on every other screen.
        addConfigRow(
            configList,
            getString(R.string.active_config_auto_login),
            DashboardPasswordStore(requireContext()).autoLogin,
        )
        // Where the SQLite file and the log actually live, since a location
        // switch moves the database out from under a running gateway.
        addConfigRow(
            configList,
            getString(R.string.active_config_data_location),
            // The active entry's label rather than the store's own: the store
            // holds every location, and the row is about the one in force.
            DataDirStore(requireContext()).active()?.displayLabel()
                ?: getString(R.string.active_config_unset),
        )
        // --- Always visible: what the app does with the gateway -----------
        addConfigRow(configList, getString(R.string.active_config_start_on_boot), config.startOnBoot)
        settings.autoUpdate?.let {
            addConfigRow(configList, getString(R.string.active_config_auto_update), it)
        }
        // --- Second tier: routing ------------------------------------------
        settings.fallbackStrategy?.takeIf { it.isNotBlank() }
            ?.let { addConfigRow(configList, getString(R.string.active_config_fallback), it) }
        settings.comboStrategy?.takeIf { it.isNotBlank() }
            ?.let { addConfigRow(configList, getString(R.string.active_config_combo_strategy), it) }
        settings.forceFallback?.let {
            addConfigRow(configList, getString(R.string.active_config_force_fallback), it)
        }
        settings.stickyRoundRobinLimit?.let {
            addConfigRow(configList, getString(R.string.active_config_sticky_limit), it.toString())
        }
        // --- Second tier: sales defaults -----------------------------------
        // Gated on the answer, not on the value: a gateway that has never had
        // a tenant sale configured omits both fields, and a card that printed
        // "Unmetered" and "No expiry" for a merchant who has never sold
        // anything states two values nobody chose.
        val quota = settings.tenantQuotaDefault
        if (quota != null) {
            addConfigRow(
                configList,
                getString(R.string.active_config_tenant_quota),
                if (quota <= 0L) getString(R.string.active_config_tenant_unmetered) else quota.toString(),
            )
        }
        val expiry = settings.tenantExpiryDays
        if (expiry != null) {
            addConfigRow(
                configList,
                getString(R.string.active_config_tenant_expiry),
                if (expiry <= 0L) getString(R.string.active_config_tenant_no_expiry)
                else getString(R.string.active_config_tenant_expiry_days, expiry),
            )
        }
        // --- Second tier: network ------------------------------------------
        settings.outboundProxyEnabled?.let {
            addConfigRow(configList, getString(R.string.active_config_outbound_proxy), it)
        }
        // Display defaults. The theme is the app's own palette choice and the
        // channel is which release stream the APK follows; both change what an
        // operator sees, and neither is the reason they opened Home.
        addConfigRow(
            configList,
            getString(R.string.active_config_theme),
            ThemeController(requireContext()).mode,
        )
        addConfigRow(
            configList,
            getString(R.string.active_config_channel),
            UpdateConfig(requireContext()).channel,
        )
        // Moved down: "start when app opens" is the setting nobody looks for on
        // Home - the other three rows in this group answer why the gateway went
        // away, and this one only explains why it started.
        addConfigRow(
            configList,
            getString(R.string.active_config_start_on_open),
            config.startOnAppOpen,
        )
// --- Always visible: credential vault ---------------------------------
        // The only vault surface in the app: the gateway's own status, read
        // once and appended on each repaint so the rows this card rebuilds
        // never leave the vault behind. `null` is a read that never landed and
        // draws nothing — the same "no row rather than a dash" rule the System
        // rows use.
        vault?.let { addVaultRows(configList, it) }
        // The fold keeps whatever the operator chose: the rows are rebuilt on every
        // settings read, and a rebuild that closed the card would undo the only
        // action available here. A card with no rows has nothing to open, but
        // that cannot happen - the settings-null branch above paints five rows,
        // so the disclosure always has something behind it.
        configBody.visibility = if (configOpen) View.VISIBLE else View.GONE
        configChevron.setImageResource(
            if (configOpen) R.drawable.ic_arrow_upward else R.drawable.ic_keyboard_arrow_down,
        )
    }

    /**
     * [renderActiveConfig] under its own name, for the test only.
     *
     * The production path reads the gateway on a coroutine, and a test that
     * waited for that read would assert on a card that had not been painted
     * yet - so the row set for the "gateway is down" case was never proven.
     * Exposing the render call itself makes that state a direct input: pass a
     * null settings object and the card is painted the way it would be after a
     * failed read, deterministically and with no looper to pump.
     */
    internal fun renderActiveConfigForTest(config: GatewayConfig, settings: DashboardSettings?) =
        renderActiveConfig(config, settings)

    /**
     * [addVaultRows] under its own name, for the test only.
     *
     * Same reason as [renderActiveConfigForTest]: painting the vault rows
     * through the fragment's own read would mean waiting on a coroutine, and
     * the claim under test — that a given status answer draws the locked row
     * and the right health line — is about the rows, not the fetch.
     */
    internal fun renderVaultRowsForTest(list: LinearLayout, status: VaultStatus) =
        addVaultRows(list, status)

    /**
     * [renderApiKeys] under its own name, for the test only.
     *
     * The production path reads two routes on a coroutine, and a test that
     * waited for those reads would assert on a card that had not been painted.
     * Exposing the render makes the spend axis a direct input: pass a key list
     * and a usage body and the card paints the way it would after both
     * answers, with no looper to pump.
     */
    internal fun renderApiKeysForTest(keys: List<ApiKeyEntry>, usage: UsageByKey) =
        renderApiKeys(keys, usage)

    /**
     * Whether Android lets the gateway run in the background.
     *
     * Read from the system rather than from a stored preference, because the
     * state is not the app's: an OEM battery manager or a Settings page the
     * operator visited changed it, and a preference copy would report what the
     * app chose rather than what is in force. [PermissionFlow.isBatteryExempt]
     * asks the system directly.
     */
    private fun batteryExempt(): Boolean = PermissionFlow(requireContext()).isBatteryExempt()

    /**
     * Reads the gateway's CLI-tool statuses into the CLI Tools card.
     *
     * One read on the same edges the key list uses: the binaries are installed
     * on the gateway's host, so the answer changes when the operator (or an
     * updater) installs one there, and a re-read on resume is what keeps the
     * chips honest. Nothing is drawn until the answer lands — an empty card on
     * a failed read is a card that has not been filled yet, not a gateway with
     * no CLIs.
     */
    private fun loadCliTools() {
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val tools = api.cliToolStatuses()
            if (view == null) return@launch
            renderCliTools(tools)
        }
    }

    /**
     * One row per tool, in the configuration card's own row shape: the tool's
     * id on the left, the state chip on the right.
     *
     * A null [CliToolStatus.installed] means the gateway could not probe that
     * tool at all, and it paints grey rather than "Not installed" — the gateway
     * reported nothing, so claiming absence from a failed probe would send the
     * operator to install something that may already be there.
     */
    private fun renderCliTools(tools: List<CliToolStatus>) {
        cliToolsList.removeAllViews()
        tools.forEach { tool ->
            addConfigRow(
                cliToolsList,
                tool.id,
                tool.installed,
                R.string.cli_tools_installed,
                R.string.cli_tools_missing,
                R.string.cli_tools_unknown,
            )
        }
    }

    private fun loadApiKeys() {
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val keys = api.apiKeys()
            // The per-key spend axis, on the same card: the keys list answers
            // "who has access" and this answers "who is spending", which is
            // the question an operator who issued keys to clients actually
            // has. The read is the API method the Usage page's panel defined
            // with nothing rendering it; a gateway without the route (it
            // arrives with v1.9.18-exp.8) answers 404, which resolves to
            // UsageByKey.empty and draws the card exactly as it was.
            val usage = runCatching { api.usageByApiKey("24h") }.getOrNull() ?: UsageByKey.empty("24h")
            if (view == null) return@launch
            renderApiKeys(keys, usage)
        }
    }
    /**
     * Reads the gateway's proxy pools and draws the card.
     *
     * One read of the same endpoint the dashboard's page reads, with
     * includeUsage so the bound counts arrive — without it the gateway omits
     * boundConnectionCount and every row would read zero, which is the one
     * number that decides whether a pool is load-bearing.
     */
    private fun loadProxyPools() {
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val pools = api.proxyPools()
            if (view == null) return@launch
            renderProxyPools(pools)
        }
    }

    /**
     * Draws one row per pool: its name, what kind of proxy it is, how many
     * connections are bound to it, and a Test button.
     *
     * An inactive pool says so in words rather than only by colour, the same
     * convention the API-key rows use. Test is the one write action on this
     * card: it asks the gateway to dial the pool's next URL, and the list is
     * re-read so the row shows the answer instead of a promise. Create, edit
     * and delete stay in the dashboard — the forms carry real credential
     * fields, and this screen is not that surface.
     */
    private fun renderProxyPools(pools: List<ProxyPool>) {
        val list = requireView().findViewById<LinearLayout>(R.id.proxy_pools_list)
        val empty = requireView().findViewById<TextView>(R.id.proxy_pools_empty)
        val count = requireView().findViewById<TextView>(R.id.proxy_pools_count)
        list.removeAllViews()
        count.text = getString(R.string.proxy_pools_count, pools.size)
        empty.visibility = if (pools.isEmpty()) View.VISIBLE else View.GONE
        val pad = (12 * resources.displayMetrics.density).toInt()
        pools.forEach { pool ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, pad / 2, 0, pad / 2)
            }
            val label = TextView(requireContext()).apply {
                text = pool.name.ifEmpty { pool.id }
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(label)
            val state = getString(
                R.string.proxy_pools_row_bound,
                if (pool.isActive) pool.type else getString(R.string.proxy_pools_inactive),
                pool.boundConnectionCount,
            )
            val value = TextView(requireContext()).apply {
                text = state
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                setTextColor(
                    com.google.android.material.color.MaterialColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                    ),
                )
            }
            row.addView(value)
            val test = com.google.android.material.button.MaterialButton(
                requireContext(),
                null,
                com.google.android.material.R.attr.materialButtonStyle,
            ).apply {
                text = getString(R.string.proxy_pools_test)
                setOnClickListener {
                    isEnabled = false
                    viewLifecycleOwner.lifecycleScope.launch {
                        DashboardApi(requireContext()).testProxyPool(pool.id)
                        if (view != null) loadProxyPools()
                    }
                }
            }
            row.addView(test)
            list.addView(row)
        }
    }


    /**
     * Reads the gateway's own usage summary and paints the card.
     *
     * One request on the screen's own open, not on the poller's cycle: the
     * totals are a 24-hour window, so a value read a minute ago is still the
     * answer, and a read per poll would spend a request per minute for a
     * number that cannot move meaningfully in one.
     *
     * A gateway that does not answer paints the empty state rather than
     * zeroes - the client maps every failure to an empty summary, which is the
     * same shape a gateway with no traffic answers with, so "no usage in the
     * last 24 hours" is the honest sentence for both. It is a shortcut with a
     * known limit: the card cannot tell a down gateway from an idle one, the
     * way the API Keys card cannot either; the status hero above answers the
     * first question.
     */
    private fun loadUsage() {
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val usage = api.usageDetails()
            if (view == null) return@launch
            renderUsage(usage)
        }
    }

    /**
     * Paints the four KPI cards and the per-provider breakdown from one
     * summary.
     *
     * Rebuilt on every read rather than updated in place, because a read can
     * change the row count: a row left over from the previous answer would
     * state a provider's spend the gateway no longer reports.
     */
    private fun renderUsage(usage: UsageDetails) {
        val root = requireView()
        fillKpi(root, R.id.kpi_requests, R.string.usage_kpi_requests, countText(usage.stats.totalRequests), successSub(usage))
        fillKpi(root, R.id.kpi_tokens, R.string.usage_kpi_tokens, countText(usage.stats.totalTokens), costSub(usage))
        fillKpi(root, R.id.kpi_errors, R.string.usage_kpi_errors, countText(usage.stats.errorCount), errorSub(usage.stats))
        fillKpi(root, R.id.kpi_latency, R.string.usage_kpi_latency, latencyText(usage.stats.avgLatencyMs), null)

        val list = root.findViewById<LinearLayout>(R.id.usage_providers_list)
        val empty = root.findViewById<TextView>(R.id.usage_empty)
        list.removeAllViews()
        empty.visibility = if (usage.byProvider.isEmpty()) View.VISIBLE else View.GONE
        usage.byProvider.forEach { bucket ->
            addUsageProviderRow(list, bucket.name, bucket.requests, bucket.tokens)
        }
    }

    internal fun renderUsageForTest(usage: UsageDetails) = renderUsage(usage)

    /** One KPI card: label, value, and a sub-line hidden when there is none. */
    private fun fillKpi(root: View, cardId: Int, labelId: Int, value: String, sub: String?) {
        val card = root.findViewById<View>(cardId)
        card.findViewById<TextView>(R.id.kpi_label).setText(labelId)
        card.findViewById<TextView>(R.id.kpi_value).text = value
        val subView = card.findViewById<TextView>(R.id.kpi_sub)
        if (sub == null) {
            subView.visibility = View.GONE
        } else {
            subView.text = sub
            subView.visibility = View.VISIBLE
        }
    }

    /** Digits grouped in threes - the gateway's number, made scannable. */
    private fun countText(value: Long): String = String.format(Locale.US, "%,d", value)

    private fun successSub(usage: UsageDetails): String? =
        usage.successRate?.let { getString(R.string.usage_kpi_success, String.format(Locale.US, "%.1f", it)) }

    private fun costSub(usage: UsageDetails): String =
        getString(R.string.usage_kpi_cost, String.format(Locale.US, "%.2f", usage.totalCost))

    /**
     * The error share, rounded, and absent when nothing was asked.
     *
     * Rounded rather than truncated: twelve errors in 1,284 requests is one
     * percent of traffic, and a truncated zero reads as a clean window that
     * had twelve failures.
     */
    private fun errorSub(stats: UsageStats): String? {
        if (stats.totalRequests <= 0) return null
        val percent = Math.round(stats.errorCount * 100.0 / stats.totalRequests).toInt()
        return getString(R.string.usage_kpi_errors_sub, percent)
    }

    /**
     * A dash when the gateway recorded no latencies: the average is derived
     * from the recent feed, and a zero there means "nothing to average", not
     * "every request took no time".
     */
    private fun latencyText(ms: Long): String =
        if (ms > 0) String.format(Locale.US, "%,d ms", ms) else "—"

    /** One provider row: the gateway's name, then its two counts, right-aligned. */
    private fun addUsageProviderRow(list: LinearLayout, name: String, requests: Long, tokens: Long) {
        val density = resources.displayMetrics.density
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = (40 * density).toInt()
        }
        row.addView(TextView(requireContext()).apply {
            text = name
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        listOf(requests, tokens).forEach { value ->
            row.addView(TextView(requireContext()).apply {
                text = countText(value)
                typeface = android.graphics.Typeface.MONOSPACE
                setTextIsSelectable(true)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.35f).apply {
                    gravity = android.view.Gravity.END
                    marginStart = (8 * density).toInt()
                }
            })
        }
        list.addView(row)
    }



    /**
     * Draws the key rows.
     *
     * A row is a name, the masked secret, and — only when the gateway handed
     * back a real value rather than a mask — a copy button. The masked rows
     * are the state the dashboard itself is in for every previously created
     * key: the plaintext was hashed away at creation and cannot be read back,
     * so offering copy there would copy a mask.
     *
     * A key with spend in the window also carries the spend under its name:
     * the request count, the token total and the cost. A key with no spend
     * carries nothing — a zero line and a "still loading" line read the same,
     * so neither is drawn.
     */
    private fun renderApiKeys(keys: List<ApiKeyEntry>, usage: UsageByKey = UsageByKey.empty("")) {
        val list = requireView().findViewById<LinearLayout>(R.id.api_keys_list)
        val empty = requireView().findViewById<TextView>(R.id.api_keys_empty)
        val count = requireView().findViewById<TextView>(R.id.api_keys_count)
        list.removeAllViews()
        count.text = getString(R.string.api_keys_count, keys.size)
        empty.visibility = if (keys.isEmpty()) View.VISIBLE else View.GONE
        // Keyed by the apiKeys row id, which is how the usage route names the
        // spend. The parser keeps rows whose key was deleted after it spent,
        // because their spend is real; here they match no live key, and a
        // number the operator cannot act on is not drawn under a stranger's
        // name — the row simply has no counterpart on this card.
        val spendById = usage.rows.filter { !it.deleted }.associateBy { it.id }
        val pad = (12 * resources.displayMetrics.density).toInt()
        keys.forEach { key ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, pad / 2, 0, pad / 2)
            }
            // The label is a column: the name, then the spend when the key has
            // any. Keeping the name's line untouched is what lets the spend be
            // added without moving anything an existing row already showed.
            val label = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            label.addView(
                TextView(requireContext()).apply {
                    text = key.name.ifEmpty { key.id }
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                },
            )
            spendById[key.id]?.takeIf { it.totals.requests > 0 }?.let { spend ->
                label.addView(
                    TextView(requireContext()).apply {
                        text = spendLine(spend)
                        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                        setTextColor(
                            com.google.android.material.color.MaterialColors.getColor(
                                this,
                                com.google.android.material.R.attr.colorOnSurfaceVariant,
                            ),
                        )
                    },
                )
            }
            row.addView(label)
            // A key the gateway can no longer show is drawn as its mask,
            // which is what the dashboard shows too. An inactive key says so
            // in words, because the row's own colour is the only other signal.
            val shown = key.key.ifEmpty { key.keyDisplay }
            val value = TextView(requireContext()).apply {
                text = if (key.isActive) shown else getString(R.string.api_keys_row_inactive)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                setTextColor(
                    com.google.android.material.color.MaterialColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                    ),
                )
            }
            row.addView(value)
            if (key.key.isNotEmpty()) {
                val copy = ImageView(requireContext()).apply {
                    setImageResource(R.drawable.ic_content_copy)
                    val p = (10 * resources.displayMetrics.density).toInt()
                    setPadding(p, p, p, p)
                    contentDescription = getString(R.string.api_keys_copied)
                    setOnClickListener {
                        val clip = requireContext().getSystemService(
                            android.content.ClipboardManager::class.java,
                        )
                        clip.setPrimaryClip(
                            android.content.ClipData.newPlainText(key.name, key.key),
                        )
                        Toast.makeText(
                            requireContext(),
                            R.string.api_keys_copied,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                row.addView(copy)
            }
            list.addView(row)
        }
    }
    private fun loadPlans() {
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val plans = api.plans()
            if (view == null) return@launch
            renderPlans(plans)
        }
    }

    /**
     * Draws the plan rows: the plan's name on the left, its two limits on the
     * right. A plan with no name falls back to its id, which the gateway
     * always writes.
     *
     * [loadPlans] under its own name, for the test only - same reason as
     * [renderActiveConfigForTest]: the production path reads the gateway on a
     * coroutine, so the row set for a gateway that answered is a direct
     * input here rather than something a test waits for.
     */
    internal fun renderPlansForTest(plans: List<PlanEntry>) = renderPlans(plans)

    private fun renderPlans(plans: List<PlanEntry>) {
        val list = requireView().findViewById<LinearLayout>(R.id.plans_list)
        val empty = requireView().findViewById<TextView>(R.id.plans_empty)
        val count = requireView().findViewById<TextView>(R.id.plans_count)
        list.removeAllViews()
        count.text = getString(R.string.plans_count, plans.size)
        empty.visibility = if (plans.isEmpty()) View.VISIBLE else View.GONE
        val pad = (12 * resources.displayMetrics.density).toInt()
        plans.forEach { plan ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, pad / 2, 0, pad / 2)
            }
            val label = TextView(requireContext()).apply {
                text = plan.name.ifEmpty { plan.id }
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(label)
            // Zero is meaningful: an unlimited plan carries 0 for both caps,
            // and the gateway writes the same 0, so the row states it rather
            // than hiding the number.
            val value = TextView(requireContext()).apply {
                text = getString(R.string.plans_row_value, plan.limitTokens, plan.rpmLimit)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                setTextColor(
                    com.google.android.material.color.MaterialColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                    ),
                )
            }
            row.addView(value)
            list.addView(row)
        }
    }

    /**
     * Reads the Guardrails card: one policy list per scope, then the audit log.
     *
     * The five reads are sequential because each is one small loopback
     * request, and a fan-out of five coroutines buys nothing on a screen
     * that also polls telemetry. The first read on a cold start is expected
     * to fail while the gateway is still starting - [loadGuardrails] runs
     * again on the stopped→running edge, and the empty notes carry the
     * state until then.
     *
     * Read from the gateway's own handlers: the policy list refuses a
     * scope-less read
     * (`internal/handlers/dashboard/guardrails.go`, HandleGetGuardrailPolicies),
     * and each row keeps the scope it was read under, so a policy bound to
     * one provider or key stays visible instead of being absorbed into a
     * scope-wide list that would hide it.
     */
    private fun loadGuardrails() {
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val policies = DashboardApi.GUARDRAIL_SCOPES.flatMap { api.guardrailPolicies(it) }
            val logs = api.guardrailLogs()
            if (view == null) return@launch
            renderGuardrailPolicies(policies)
            renderGuardrailLogs(logs)
        }
    }

    /**
     * Draws the policy rows, grouped under the scope they were read from.
     *
     * Grouped rather than flat because the same policy name can exist at
     * two scopes, and a row without its scope is a row whose precedence
     * the operator has to look up. Rows are ordered by the scope's own
     * answer; the order the gateway writes them in is kept.
     *
     * The second line carries what the gateway stored in `config`: the
     * detector names and the action verb, which are the gateway's own
     * vocabulary. A disabled policy still says so with a pill, because a
     * row that vanished when it was switched off would leave nothing to
     * switch back on.
     */
    private fun renderGuardrailPolicies(policies: List<GuardrailPolicy>) {
        guardrailPoliciesList.removeAllViews()
        guardrailPoliciesCount.text = getString(R.string.guardrails_policies_count, policies.size)
        guardrailPoliciesEmpty.visibility = if (policies.isEmpty()) View.VISIBLE else View.GONE
        policies.groupBy { it.scope }.forEach { (scope, rows) ->
            addGuardrailScopeHeader(guardrailPoliciesList, scope)
            rows.forEach { policy ->
                val pad = (12 * resources.displayMetrics.density).toInt()
                val row = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, pad / 2, 0, 0)
                }
                row.addView(TextView(requireContext()).apply {
                    text = policy.name.ifEmpty { policy.id }
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(pill(policy.enabled))
                guardrailPoliciesList.addView(row)
                val scopeLabel = if (policy.scopeId.isEmpty()) scope else "$scope/${policy.scopeId}"
                val detectors = policy.detectors.joinToString(", ")
                    .ifEmpty { getString(R.string.guardrails_policy_no_detectors) }
                addGuardrailDetail(
                    guardrailPoliciesList,
                    getString(R.string.guardrails_policy_detail, scopeLabel, detectors, policy.action),
                )
            }
        }
    }

    /**
     * Draws the audit-log rows: which detector fired, with which action and
     * severity, on which request, and when.
     *
     * The reason line sits under the detector line for the same reason the
     * policy detail line does: the row's first line answers "what fired",
     * and the second answers "what the engine did about it", which is a
     * different question read at a different moment. The gateway's
     * `findings` field carries the match list, not the redacted text, and
     * is not drawn — a phone screen does not have the room a match list
     * needs to be legible.
     */
    private fun renderGuardrailLogs(logs: List<GuardrailLog>) {
        guardrailLogsList.removeAllViews()
        guardrailLogsEmpty.visibility = if (logs.isEmpty()) View.VISIBLE else View.GONE
        logs.forEach { log ->
            addGuardrailRow(
                guardrailLogsList,
                getString(R.string.guardrails_log_row, log.detector, log.action, log.direction),
            )
            addGuardrailDetail(
                guardrailLogsList,
                getString(R.string.guardrails_log_detail, log.severity, log.reason, log.createdAt),
            )
        }
    }

    /** One scope's label above its rows. */
    private fun addGuardrailScopeHeader(list: LinearLayout, scope: String) {
        val top = (12 * resources.displayMetrics.density).toInt()
        list.addView(TextView(requireContext()).apply {
            text = scope
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
            setPadding(0, top, 0, 0)
        })
    }

    /** One log row's first line. */
    private fun addGuardrailRow(list: LinearLayout, text: String) {
        list.addView(TextView(requireContext()).apply {
            this.text = text
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextIsSelectable(true)
        })
    }

    /** The muted second line under a policy or log row: the gateway's own values. */
    private fun addGuardrailDetail(list: LinearLayout, text: String) {
        list.addView(TextView(requireContext()).apply {
            this.text = text
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            setTextColor(
                com.google.android.material.color.MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                ),
            )
        })
    }

    /**
     * Asks for a name, then creates the key.
     *
     * The dialog is a one-field form because the gateway mints the secret: the
     * only thing the operator decides is what the key is called, and a blank
     * name is refused rather than defaulted — the dashboard's own dialog
     * disables Create until the name is non-empty.
     *
     * After a successful create the list is re-read from scratch. The new key's
     * plaintext is still in the create response, which is the only time the
     * gateway ever returns it, so the row is drawn from that response and the
     * copy button it carries points at the real value rather than a mask.
     */
    private fun askCreateApiKey() {
        val view = layoutInflater.inflate(R.layout.dialog_api_key_create, null)
        val input = view.findViewById<com.google.android.material.textfield.TextInputEditText>(
            R.id.api_key_name_input,
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.api_keys_create)
            .setView(view)
            .setPositiveButton(R.string.api_keys_create) { _, _ ->
                createApiKey(input.text?.toString()?.trim().orEmpty())
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Creates the key and re-reads the list, reporting the gateway's answer. */
    private fun createApiKey(name: String) {
        if (name.isEmpty()) {
            Toast.makeText(requireContext(), R.string.api_key_form_name_required, Toast.LENGTH_SHORT).show()
            return
        }
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val result = api.createApiKey(name)
            if (view == null) return@launch
            when (result) {
                is ApiClient.Result.Ok -> {
                    // The gateway answers with the key itself, flat: the
                    // dashboard reads `res.key` off the same body.
                    // The create response carries the id and the key but not
                    // the name (the dashboard's own client types it as
                    // {success, id, key}), so the row is named from what the
                    // operator asked for rather than from a field that is not
                    // there.
                    val body = JSONObject(result.body.toString()).put("name", name)
                    val created = ApiKeyEntry.from(body)
                    Toast.makeText(requireContext(), R.string.api_keys_created, Toast.LENGTH_SHORT).show()
                    loadApiKeys()
                    // The one response that still carries the plaintext.
                    showCreatedKey(created)
                }
                else -> Toast.makeText(
                    requireContext(),
                    R.string.api_keys_create_failed,
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * Shows the newly created key once, with a copy button.
     *
     * This is the only screen that can show it: the gateway stores a hash and
     * returns the plaintext exactly once, so a list re-read afterwards shows
     * the mask instead.
     */
    private fun showCreatedKey(key: ApiKeyEntry) {
        val value = key.key.ifEmpty { key.keyDisplay }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(key.name)
            .setMessage(value)
            .setPositiveButton(R.string.api_keys_copied) { _, _ ->
                val clip = requireContext().getSystemService(
                    android.content.ClipboardManager::class.java,
                )
                clip.setPrimaryClip(
                    android.content.ClipData.newPlainText(key.name, value),
                )
                Toast.makeText(requireContext(), R.string.api_keys_copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Reads the combo list from the gateway and paints its rows.
     *
     * The list is re-read from scratch after every create or delete rather
     * than edited in place: the row the gateway returns after a write is the
     * only authoritative one (its model count is derived, its id was minted
     * server-side), and a row this screen guessed at could disagree with the
     * dashboard the operator checks it against.
     */
    private fun loadCombos() {
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val combos = api.combos()
            if (view == null) return@launch
            renderCombos(combos)
        }
    }

    /**
     * Draws the combo rows: a name, its strategy and model count, and a
     * delete button per row.
     *
     * The row is built in code rather than inflated from a row layout for the
     * same reason the key rows are: a combo list is short and a row is three
     * views. A strategy the gateway did not set renders as the telemetry dash
     * rather than as an empty string, which reads as a rendering fault.
     */
    private fun renderCombos(combos: List<ComboEntry>) {
        val list = requireView().findViewById<LinearLayout>(R.id.combos_list)
        val empty = requireView().findViewById<TextView>(R.id.combos_empty)
        val count = requireView().findViewById<TextView>(R.id.combos_count)
        list.removeAllViews()
        count.text = getString(R.string.combos_count, combos.size)
        empty.visibility = if (combos.isEmpty()) View.VISIBLE else View.GONE
        val pad = (12 * resources.displayMetrics.density).toInt()
        combos.forEach { combo ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, pad / 2, 0, pad / 2)
            }
            val label = TextView(requireContext()).apply {
                text = combo.name.ifEmpty { combo.id }
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(label)
            val value = TextView(requireContext()).apply {
                text = getString(
                    R.string.combos_row_format,
                    combo.strategy.ifBlank { TELEMETRY_DASH },
                    combo.modelCount,
                )
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                setTextColor(
                    com.google.android.material.color.MaterialColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                    ),
                )
            }
            row.addView(value)
            val delete = ImageView(requireContext()).apply {
                setImageResource(R.drawable.ic_delete)
                val p = (10 * resources.displayMetrics.density).toInt()
                setPadding(p, p, p, p)
                contentDescription = getString(R.string.combos_delete)
                setOnClickListener { confirmDeleteCombo(combo) }
            }
            row.addView(delete)
            list.addView(row)
        }
    }

    /**
     * Asks for a name, then creates the combo.
     *
     * A name is the only field the gateway requires — its create handler
     * defaults the strategy to `fallback` and stores whatever model list it
     * is given, so a combo created here starts empty and takes its members
     * from the dashboard's rules editor. That is a deliberate limit, not a
     * missing feature: the rules editor is the dashboard's (§4.7), and
     * accepting a model list here would be a second, thinner version of it.
     * A blank name is refused by the gateway with a 400, so it is refused
     * here first, with the reason in words rather than a failed request.
     */
    private fun askCreateCombo() {
        val view = layoutInflater.inflate(R.layout.dialog_combo_create, null)
        val input = view.findViewById<com.google.android.material.textfield.TextInputEditText>(
            R.id.combo_name_input,
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.combos_create)
            .setView(view)
            .setPositiveButton(R.string.combos_create) { _, _ ->
                createCombo(input.text?.toString()?.trim().orEmpty())
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Creates the combo and re-reads the list, reporting the gateway's answer. */
    private fun createCombo(name: String) {
        if (name.isEmpty()) {
            Toast.makeText(requireContext(), R.string.combo_form_name_required, Toast.LENGTH_SHORT).show()
            return
        }
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val result = api.createCombo(JSONObject().put("name", name))
            if (view == null) return@launch
            if (result is ApiClient.Result.Ok) {
                Toast.makeText(requireContext(), R.string.combos_created, Toast.LENGTH_SHORT).show()
                loadCombos()
            } else {
                Toast.makeText(
                    requireContext(),
                    R.string.combos_create_failed,
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * Confirms before a delete, then deletes.
     *
     * The confirmation names the consequence rather than the row: a combo is
     * addressed by name by every caller routing through it, so removing one
     * breaks those callers, and "Delete combo?" alone does not say so.
     */
    private fun confirmDeleteCombo(combo: ComboEntry) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(combo.name.ifEmpty { combo.id })
            .setMessage(R.string.combos_delete_confirm)
            .setPositiveButton(R.string.combos_delete) { _, _ -> deleteCombo(combo.id) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Deletes the combo and re-reads the list either way. */
    private fun deleteCombo(id: String) {
        val api = DashboardApi(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val result = api.deleteCombo(id)
            if (view == null) return@launch
            Toast.makeText(
                requireContext(),
                if (result is ApiClient.Result.Ok) R.string.combos_deleted else R.string.combos_delete_failed,
                if (result is ApiClient.Result.Ok) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
            ).show()
            // A refused delete leaves the row in place, and the only way the
            // screen can show that is to ask the gateway again.
            loadCombos()
        }
    }

    override fun onResume() {
        super.onResume()
        startPoller()
        refreshStatus()
        // Re-read on every resume: the connector can be started or stopped from
        // the dashboard, and an address that was published while this screen
        // was in the background is the one thing here that must not be stale.
        renderAddresses(GatewayConfig(requireContext()))
        // A key can be minted or revoked from the dashboard while this screen
        // is in the background, so the list is re-read from the gateway rather
        // than trusted from what this screen last drew.
        loadApiKeys()
        // Same reason: a combo can be created or deleted from the dashboard's
        // own combos view, and a row this screen still shows is one the gateway
        // no longer has.
        loadCombos()
        // A breaker can trip while this screen is in the background - a
        // provider that starts failing does it on its own schedule - so the
        // rows are re-read rather than trusted from what was last drawn.
        modelHealth.start()
        // Same reason: a CLI installed on the gateway's host while this screen
        // was in the background has to show up as installed on resume.
        loadCliTools()
        // Same reason, sharper consequence: the configuration card states the
        // access policy, and an operator who were reading a stale "Require
        // login: on" after turning it off from the dashboard would be told the
        // wrong reason their key was refused.
        loadActiveConfig()
        // Same reason: a rotate from the dashboard arms the vault, and a card
        // still claiming "Unlocked (plaintext)" afterwards would understate
        // what protects the credentials.
        loadVaultStatus()
    }

    override fun onPause() {
        super.onPause()
        // The poller is a daemon thread, so it would otherwise outlive this
        // screen and keep waking for a UI nobody is looking at.
        poller?.interrupt()
        poller = null
    }
    private fun startPoller() {
        val next = Thread {
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val alive = GatewayService.isRunning()
                    view?.post { applyStatus(alive) }
                    // Telemetry only while the gateway is up: the child's
                    // /proc entries do not exist when it is stopped, so a
                    // read then is a guaranteed null rendered as a dash.
                    if (alive && telemetry.enabled) telemetry.sample()
                    Thread.sleep(1_000)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        next.name = "launcher-status-poller"
        next.isDaemon = true
        next.start()
        poller = next
    }
    /**
     * Reads the running flag and paints it. Called from the poller and once on
     * resume, so the screen is correct before the first tick rather than after
     * it.
     */
    private fun refreshStatus() {
        applyStatus(GatewayService.isRunning())
    }

    /**
     * Paints the gateway's state.
     *
     * The guard is the point: [startPoller] interrupts its thread on pause, but
     * a post already in the main looper's queue still runs, and it runs after
     * the fragment's view is gone. Every read here goes through
     * [requireContext] - the uptime string, the address rows, the config the
     * hero paints from - so one late tick paints into a dead fragment and
     * throws IllegalStateException from a code path the operator never called.
     * Returning on `!isAdded` drops that tick: the next resume starts a fresh
     * poller and repaints from scratch, so nothing is lost by skipping it.
     */
    private fun applyStatus(alive: Boolean) {
        if (!isAdded) return
        // The System rows come from the gateway over HTTP, so they can only be
        // read once it is listening. onViewCreated runs earlier than that on a
        // cold start, which is why the first attempt is expected to fail; the
        // stopped→running edge is where those rows become readable, and it is
        // also where the stale failure text has to be replaced. Re-reading on
        // every tick would cost a request per second for data that only
        // changes when the operator restarts, so the edge is the trigger.
        // Connector state is read on a slow loop, not only on the
        // resume/edge: a connector can be started or dropped by the gateway
        // (a Tailscale node resumed at boot, a Cloudflare tunnel rotated or
        // recovered by the watchdog) while this screen is open, and the card
        // and the address rows would keep showing what they saw at open. The
        // interval is 15s because both answers only change when a connector
        // starts or stops - a per-tick read would be a request per second for
        // a value that is almost always identical.
// The publisher rows on the address card are read here, not from the
// tunnel card: the controls live on Settings now, and this screen reads
// the gateway directly so a connector the dashboard or the watchdog
// changed is not stale on a card that answers "where can I reach it".
// The read is gated rather than unconditional: the poller calls this once
// a second, and an unconditional read spends two gateway requests per
// second for values that change when a connector starts or stops. A
// config change inside the interval still reads, because the rows show
// the configured host and port.
        val hosts = listOf(
            GatewayConfig(requireContext()).dashboardUrl().bareHost(),
            GatewayConfig(requireContext()).reachableFromNetwork().bareHost(),
        ).joinToString("|")
        val configChanged = hosts != lastAddressHosts
        lastAddressHosts = hosts
        val nowMs = SystemClock.elapsedRealtime()
        if (alive && shouldReadAddresses(nowMs, lastAddressReadAt, configChanged)) {
            lastAddressReadAt = nowMs
            renderAddresses(GatewayConfig(requireContext()))
        }
        if (alive && lastAlive != true) {
            loadSystemStats()
            // Same edge, same cause: the guardrail policy rows and the audit
            // log only answer once the gateway listens, and a cold start
            // reads them before it does. The empty notes are the state the
            // operator would otherwise be left reading.
            loadGuardrails()
            // Same edge, same cause: a cold start reads the settings before the
            // gateway listens, and the configuration card would render its
            // unreadable line for a gateway that is, a moment later, answering.
            loadActiveConfig()
            // Same edge, same cause: a cold start reads the tunnel status
            // before the gateway listens, and the address card would draw the
            // addresses it saw then.
            renderAddresses(GatewayConfig(requireContext()))
        }
        lastAlive = alive
        statusDot.setBackgroundResource(
            if (alive) R.drawable.status_dot_running else R.drawable.status_dot_stopped,
        )
        statusText.text = getString(
            if (alive) R.string.launcher_status_running else R.string.launcher_status_stopped,
        )
        // One button, two verbs. The gateway's own state picks the label: "Run"
        // when it is down, "Restart" once it is up. Drawing the verb the state
        // rules out - a Run on a gateway that is already running - is what made
        // the previous labels wrong, so the label is read from [alive] rather
        // than assumed, and Stop is the only button that has nothing to do
        // when the gateway is down.
        runButton.setText(if (alive) R.string.action_restart else R.string.action_run)
        runButton.isEnabled = true
        stopButton.isEnabled = alive
        val config = GatewayConfig(requireContext())
        // The hero card's uptime line. The start time is the service's, not
        // this screen's: the gateway outlives the fragment, and a screen that
        // began counting when it opened would show a long-running gateway as
        // "Up 0s" every time the operator came back to this tab - which is
        // exactly what the screenshot showed before this read the service.
        val now = SystemClock.elapsedRealtime()
        val since = GatewayService.startedAt()
        statusUptime.text = if (alive && since > 0L) {
            getString(R.string.hero_uptime, formatUptime(now - since))
        } else {
            ""
        }
    }
    /** "3h 42m", the reference screen's own format. Days are not spelled out. */
    private fun formatUptime(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        return when {
            h > 0 -> getString(R.string.hero_uptime_hours, h, m)
            m > 0 -> getString(R.string.hero_uptime_minutes, m)
            else -> getString(R.string.hero_uptime_seconds, total)
        }
    }
    /**
     * Fills the address card: this device, the LAN, then whatever a connector
     * publishes.
     *
     * The card answers "where do I open the dashboard", and the answer is more
     * than one address the moment a connector is up. A single line could only
     * show one of them, so the operator read an address that worked from this
     * phone and then found the same address refused from another device.
     *
     * Rows are added in the order the operator needs them - the one that always
     * works first, then the one that needs the same network, then the one that
     * works from anywhere - and a row whose address does not exist is simply
     * not drawn, because a dash would read as a zero.
     */
    private fun renderAddresses(config: GatewayConfig) {
        // The publisher rows are read off the main thread and redrawn when they
        // land: two calls, so the card's first paint carries only the addresses
        // that need no connector rather than waiting on both.
        readPublisherStatus { (cloudflare, tailnet) ->
            // Called from the status poll as well as from the publisher read, so
            // the row set is compared before rebuilding: removeAllViews on every
            // tick would throw away and re-inflate three rows per second for a
            // list that changes maybe twice a session.
            val signature = listOf(
                config.dashboardUrl().bareHost(),
                config.reachableFromNetwork().bareHost(),
                cloudflare,
                tailnet,
            ).joinToString("|")
            if (signature == lastAddressSignature) return@readPublisherStatus
            lastAddressSignature = signature
            addressList.removeAllViews()
            addAddressRow(addressList, R.string.address_kind_this_device, config.dashboardUrl().bareHost())
            addAddressRow(addressList, R.string.address_kind_same_network, config.reachableFromNetwork().bareHost())
            // Two connectors can be up at once - a Cloudflare tunnel and an
            // embedded Tailscale node do not exclude each other - and they are
            // reached from different places. Folding both into one "Internet"
            // row showed one of the two addresses and silently dropped the
            // other, so each gets its own row and each is labelled with where it
            // works from. Neither when both are down: a row is an address that
            // exists, and the fallback that used to sit here printed a dead
            // alias as if the gateway were reachable from the internet.
            addAddressRow(addressList, R.string.address_kind_internet, cloudflare.bareHost())
            addAddressRow(addressList, R.string.address_kind_tailnet, tailnet.bareHost())
            // The count in the card header answers "how many ways in are there"
            // without reading the rows, and a card with none says so rather than
            // showing an empty header.
            val count = addressList.childCount
            addressCount.text = resources.getQuantityString(R.plurals.address_active_count, count, count)
        }
    }

    /**
     * The publisher's addresses, read for the rows on the address card only.
     *
     * The tunnel card that owns these connectors' controls lives on Settings;
     * Home keeps the read because "which addresses can I reach the gateway on"
     * is the question this screen answers, and the tunnel addresses are part of
     * that answer. Read straight from the gateway rather than from the Settings
     * section: a status Home needed but did not own would be a second tunnel
     * surface to keep in step.
     *
     * Two calls, because the gateway keeps them apart: `status` for the
     * Cloudflare tunnel, `tailscaleCheck` for the embedded node. The node's URL
     * is not on the tunnel object, and reading only one would drop an address
     * that does work.
     */
    private fun readPublisherStatus(block: (Pair<String, String>) -> Unit) {
        viewLifecycleOwner.lifecycleScope.launch {
            val status = runCatching { tunnelApi.status() }.getOrNull()
            val cloudflare = if (status?.live == true) status.address.orEmpty() else ""
            val tailnet = runCatching { tunnelApi.tailscaleCheck() }
                .getOrNull()
                ?.tunnelUrl
                .orEmpty()
            // The block paints rows, so it needs an attached fragment.
            if (view == null) return@launch
            block(cloudflare to tailnet)
        }
    }
    /** Drops the scheme so a row stays one line and stays monospace. */
    private fun String.bareHost(): String = removePrefix("https://").removePrefix("http://").removeSuffix("/")
    /**
     * One endpoint row: interface icon, descriptive label, monospace value,
     * copy affordance - the Terracotta Operator design system's Addresses Card
     * row. The value is monospace because that is what the design system asks
     * for ("IP addresses, loopback addresses, port numbers... ensure tabular
     * readability"), and two addresses of different lengths then line up.
     *
     * Built in code rather than as an XML `<include>`: the row is created only
     * when an address exists, and a row that is not there is a row whose
     * address does not exist yet. A dash in its place would read as a zero.
     */
    private fun addAddressRow(list: LinearLayout, labelRes: Int, address: String) {
        if (address.isBlank()) return
        val density = resources.displayMetrics.density
        fun px(value: Int) = (value * density).toInt()
        val row = LinearLayout(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = px(48)
            setBackgroundResource(android.R.drawable.list_selector_background)
            setOnClickListener { copyText(getString(labelRes), address) }
        }
        val icon = ImageView(requireContext()).apply {
            setImageResource(R.drawable.ic_endpoint_device)
            imageTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(requireContext(), R.color.icon_muted),
            )
        }
        row.addView(icon, LinearLayout.LayoutParams(px(20), px(20)))
        val column = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), px(10), 0, px(10))
        }
        column.addView(TextView(requireContext()).apply {
            text = getString(labelRes)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
        })
        column.addView(TextView(requireContext()).apply {
            text = address
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        })
        row.addView(column, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(ImageView(requireContext()).apply {
            setImageResource(R.drawable.ic_copy)
            imageTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(requireContext(), R.color.icon_muted),
            )
            contentDescription = getString(R.string.action_copy)
            setPadding(px(6), px(6), px(6), px(6))
        }, LinearLayout.LayoutParams(px(28), px(28)))
        list.addView(row)
    }
    /** Writes a value to the clipboard and confirms it with a toast. */
    private fun copyText(label: String, value: String) {
        val clipboard = requireContext().getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, value))
        android.widget.Toast.makeText(requireContext(), getString(R.string.address_copied, label), android.widget.Toast.LENGTH_SHORT).show()
    }
}

/**
 * The spend line under a key's name on the API-keys card: requests, tokens, cost.
 *
 * Cost is the number the operator acts on, and per-key spend is usually
 * fractions of a cent per request — so the format keeps four decimals under a
 * dollar and two above. A plain `$%.2f` renders real spend as `$0.00`, and a
 * row reading free for money spent is worse than no row. Tokens use the
 * compact K/M scale because the totals reach six figures and the line has to
 * fit one row next to a mask.
 */
/**
 * Whether the address card may spend its two publisher reads now.
 *
 * The poller calls [HomeFragment.applyStatus] once a second. The publisher rows
 * change only when a connector starts or stops, so a read per tick was two
 * gateway requests per second for values that are almost always identical —
 * measured ~120 requests a minute on a phone with Home open. The file's own
 * 15 s comment documented the intent; the unconditional call at the end of
 * applyStatus made it dead. `force` covers the stopped→running edge and a
 * config change (the rows show the configured host and port).
 */
internal fun shouldReadAddresses(nowMs: Long, lastReadMs: Long, force: Boolean): Boolean =
    force || nowMs - lastReadMs >= ADDRESS_READ_INTERVAL_MS

internal const val ADDRESS_READ_INTERVAL_MS = 15_000L

internal fun spendLine(spend: UsageKeyRow): String {
    val tokens = spend.totals.tokens
    val shown = when {
        tokens >= 1_000_000 -> String.format(Locale.US, "%.1fM", tokens / 1_000_000.0)
        tokens >= 1_000 -> String.format(Locale.US, "%.1fK", tokens / 1_000.0)
        else -> tokens.toString()
    }
    val cost = when {
        spend.totals.cost >= 1.0 -> String.format(Locale.US, "$%.2f", spend.totals.cost)
        else -> String.format(Locale.US, "$%.4f", spend.totals.cost)
    }
    return String.format(Locale.US, "%d req", spend.totals.requests) +
        " · " + shown + " tok" +
        " · " + cost
}
