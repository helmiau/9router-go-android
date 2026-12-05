package go.ninerouter.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.core.content.ContextCompat
import com.google.android.material.color.MaterialColors
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/**
 * The native settings and control screen.
 *
 * This screen owns three things the dashboard cannot: where the gateway stores
 * its data, which port it listens on, and the run/stop/restart controls. The
 * dashboard is served *by* the gateway, so it cannot configure the gateway's own
 * bind address — changing the port from inside a page that is being served on
 * that port is a change that takes the page away with it. That is why this is a
 * separate native surface rather than another tab in the WebView.
 *
 * The controls are deliberately blunt: Run starts the service, Stop drains the
 * child through the shutdown endpoint and then destroys it, Restart does both in
 * order. Each one says what it is about to do before doing it, because the
 * effect of Restart on an in-flight stream is visible to whoever is using the
 * gateway at that moment.
 */
class SettingsFragment : Fragment() {
    private companion object {
        const val LOG_TAG = "Settings"

        /**
         * How long to wait for the gateway's port to stop answering, and how
         * often to ask. The stop path drains on a bounded budget, so twenty
         * half-second probes give the drain time to finish without ever
         * blocking the dialog for longer than that budget.
         */
        const val DRAIN_ATTEMPTS = 20
        const val DRAIN_POLL_MS = 500L
    }
    /**
     * The inflated layout, held as a field rather than read through the
     * fragment's own `view` property: that property is nullable and it is
     * cleared on the way out of the view lifecycle, so every findViewById in a
     * helper would have to null-check a view that the fragment only created
     * once.
     */
    private lateinit var root: View
    private lateinit var config: GatewayConfig
    private lateinit var updateConfig: UpdateConfig

    /**
     * The startup switches and the battery exemption, on the card that moved
     * here from Home.
     *
     * All three answer "who starts the gateway", which is a preference this
     * screen holds - not "what state is it in", which is Home's question. On
     * Home they sat under the status hero and read as part of the answer to
     * "is it up?".
     */
    private lateinit var startOnOpenSwitch: com.google.android.material.materialswitch.MaterialSwitch
    private lateinit var startOnBootSwitch: com.google.android.material.materialswitch.MaterialSwitch
    private lateinit var debugLogSwitch: com.google.android.material.materialswitch.MaterialSwitch
    private lateinit var batteryExemptStatus: TextView
    private lateinit var batteryExemptButton: Button
    private lateinit var permissionFlow: PermissionFlow

    /**
     * The bind address & port card that moved here from Home.
     *
     * [validate], [refreshValidation] and [save] travel with it; the in-flight
     * "restarting" painting they used to trigger on Home does not, because that
     * belongs to Home's status hero and its poller - this screen writes the
     * address and restarts the gateway, and Home repaints from its own loop.
     */
    private lateinit var saveButton: Button
    private lateinit var portInput: com.google.android.material.textfield.TextInputEditText
    private lateinit var validationText: TextView
    private lateinit var bindPortPill: TextView

    /**
     * The publishing & tunnels section, moved here from Home.
     *
     * Kept as one object rather than split into its two halves: the card's
     * controls and the status it publishes are the same read on the same
     * lifecycle, and Home's Addresses card still reads [ReachabilitySection.
     * lastStatus] and `tailscaleUrl` from it - so this is a move of the
     * *controls*, not a second tunnel surface.
     *
     * Internal with a private setter, the way [dashboardSettings] is: the
     * section is constructed in `onCreateView` and read only here, but the
     * scope it runs on is a §4.4 contract a test has to be able to see.
     */
    internal lateinit var reachability: ReachabilitySection
        private set

    private lateinit var dataDirList: LinearLayout
    private lateinit var addDataDirButton: Button

    /** The "put a saved location back" door, distinct from [addDataDirButton]. */
    private lateinit var restoreLocationButton: Button

    /** The search box beside the location list; only visible on a long list. */
    private lateinit var dataDirFilter: EditText

    /** The "N of M shown" line under the search box; hidden until a query hides something. */
    private lateinit var dataDirFilterCount: TextView

    /** The query the operator typed, kept across a rebuild of the rows. */
    private var dataDirQuery = ""
    private lateinit var backupDbButton: Button
    private lateinit var restoreDbButton: Button
    private lateinit var dataDirStatus: TextView
    private lateinit var dataDirStore: DataDirStore

    /**
     * The entry that "export, then remove" is waiting on.
     *
     * The picker answers asynchronously, so the row has to survive the trip out
     * to the system picker and back. Held only until the export resolves, and
     * cleared either way so a later export is not followed by a stale removal.
     */
    private var pendingExportRemove: DataDirEntry? = null

    /**
     * The document pickers the tunnel card's export/import offer.
     *
     * Registered as fragment properties, not inside the view, because a
     * launcher registered after the fragment is created throws; and held
     * here rather than on the section because a fragment is the thing that
     * gets its own answer back from a result-returning intent. The section
     * holds the pickers' contract and nothing more.
     */
    private val tunnelBackupLaunchers = object : ReachabilitySection.BackupLaunchers {
        private val createExport =
            registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                reachability.onExportPicked(uri)
            }
        private val openImport =
            registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                reachability.onImportPicked(uri)
            }
        override fun createExport(onResult: (Uri?) -> Unit) {
            createExport.launch("9router-tunnel-backup.json")
        }
        override fun openImport(onResult: (Uri?) -> Unit) {
            openImport.launch(arrayOf("application/json", "text/plain"))
        }
    }

    /**
     * The folder picker for the database location.
     *
     * A field-level launcher, registered before the view exists: the system
     * requires `registerForActivityResult` to be called during fragment
     * initialization, and a launcher assigned inside `onCreateView` would be a
     * lateinit property that the click listener could reach before the
     * assignment ran — an UninitializedPropertyAccessException on the first tap.
     */
    private val dataDirPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            onDataDirPicked(uri)
        }

    /**
     * Where an exported archive is written.
     *
     * Field-level, like [dataDirPicker]: a launcher registered inside
     * `onCreateView` would be a lateinit property the click listener can reach
     * before the assignment ran, and the export would throw on the first tap
     * rather than on any real failure.
     *
     * A null uri is a cancelled picker, not an error: nothing is written and
     * nothing is reported.
     */
    private val backupExportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) exportDatabase(uri)
        }

    /** The archive an import reads. Any MIME type, because a picked file is not always named `.zip`. */
    private val restorePickLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) confirmRestore(uri)
        }

    /**
     * Density-independent pixels, read from the host's own metrics.
     *
     * The same helper the dashboard settings form defines: both screens build
     * rows by hand rather than by layout, and both need the one conversion. Kept
     * private per screen because the row builders it feeds are also private.
     */
    private val Int.dp: Int get() = (this * resources.displayMetrics.density).toInt()

    private lateinit var channelInput: AutoCompleteTextView
    private lateinit var currentPasswordInput: EditText
    private lateinit var newPasswordInput: EditText
    private lateinit var passwordStatus: TextView
    private lateinit var autoLoginSwitch: com.google.android.material.materialswitch.MaterialSwitch
    private lateinit var passwordStore: DashboardPasswordStore
    private lateinit var updateStatus: TextView
    private lateinit var checkUpdateButton: Button
    private lateinit var updateBinaryButton: Button
    /**
     * The binary-only update [checkForUpdate] last found, kept so the button
     * that reveals it installs what the check actually offered.
     *
     * Re-running the check inside the click handler instead would spend another
     * request per press and, worse, would install a release the operator has
     * not been shown the version of.
     */
    private var pendingBinary: UpdateCheck.BinaryOnly? = null
    private lateinit var themeController: ThemeController
    private lateinit var themeInput: AutoCompleteTextView
    /** The tenant panel's rows, kept so a rebuild does not re-prompt for a credential. */
    private lateinit var displayPrefs: DashboardDisplayPrefs
    private lateinit var advancedSettingsSwitch: com.google.android.material.materialswitch.MaterialSwitch

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = inflater.inflate(R.layout.fragment_settings, container, false)
        // Every helper in this fragment reaches for the inflated layout
        // through `root`, and the field is declared lateinit because the
        // fragment's own `view` property is nullable and cleared on the way
        // out of the view lifecycle. It has to be assigned here, before any
        // helper runs: reflectTheme() below is the first of them, and an
        // unassigned `root` is an UninitializedPropertyAccessException that
        // takes the whole Settings screen down on open.
        root = view
        permissionFlow = PermissionFlow(requireContext())
        startOnOpenSwitch = view.findViewById(R.id.switch_start_on_open)
        startOnBootSwitch = view.findViewById(R.id.switch_start_on_boot)
        batteryExemptStatus = view.findViewById(R.id.battery_exempt_status)
        batteryExemptButton = view.findViewById(R.id.button_battery_exempt)
        // Each switch writes its own setting on the press and nothing else: the
        // app-open one takes effect on the next open, the boot one on the next
        // boot. The listener is set after isChecked so the initial render does
        // not write back a value the operator never chose.
        startOnOpenSwitch.isChecked = GatewayConfig(requireContext()).startOnAppOpen
        startOnBootSwitch.isChecked = GatewayConfig(requireContext()).startOnBoot
        startOnOpenSwitch.setOnCheckedChangeListener { _, checked ->
            GatewayConfig(requireContext()).startOnAppOpen = checked
        }
        startOnBootSwitch.setOnCheckedChangeListener { _, checked ->
            GatewayConfig(requireContext()).startOnBoot = checked
        }
        // Reads debugLog, writes debugLog: one variable, no derived state. The
        // gateway reads LOG_LEVEL at its own init, so the effect lands on the
        // next start and nothing here has to invalidate a cached child.
        debugLogSwitch = view.findViewById(R.id.switch_debug_log)
        debugLogSwitch.isChecked = GatewayConfig(requireContext()).debugLog
        debugLogSwitch.setOnCheckedChangeListener { _, checked ->
            GatewayConfig(requireContext()).debugLog = checked
        }
        batteryExemptButton.setOnClickListener { requestBatteryExemption() }
        refreshBatteryExemption()
        saveButton = view.findViewById(R.id.button_save)
        portInput = view.findViewById(R.id.input_port)
        validationText = view.findViewById(R.id.validation_text)
        bindPortPill = view.findViewById(R.id.bind_port_pill)
        portInput.setText(GatewayConfig(requireContext()).portOrDefault().toString())
        bindPortPill.text = GatewayConfig(requireContext()).portOrDefault().toString()
        val bindWatcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = refreshValidation()
        }
        portInput.addTextChangedListener(bindWatcher)
        // The address is written straight to the config rather than through a
        // dialog, because the change is not destructive: the gateway keeps
        // serving on the old port until it is restarted, and the toast says so.
        saveButton.setOnClickListener { save() }
        refreshValidation()
        reachability = ReachabilitySection(
            requireActivity(),
            // The view's own scope, not the fragment's: the fragment outlives its
            // view on the back stack, and a network callback that outlives the
            // switch that sent it paints a destroyed view — the §4.4 landmine.
            viewLifecycleOwner.lifecycleScope,
            view.findViewById(R.id.reachability),
            tunnelBackupLaunchers,
        )
        reachability.attach()
        config = GatewayConfig(requireContext())
        updateConfig = UpdateConfig(requireContext())

        channelInput = view.findViewById(R.id.input_channel)
        updateStatus = view.findViewById(R.id.update_status)
        checkUpdateButton = view.findViewById(R.id.button_check_update)
        updateBinaryButton = view.findViewById(R.id.button_update_binary)
        currentPasswordInput = view.findViewById(R.id.input_current_password)
        newPasswordInput = view.findViewById(R.id.input_new_password)
        passwordStatus = view.findViewById(R.id.password_status)
        passwordStore = DashboardPasswordStore(requireContext())
        autoLoginSwitch = view.findViewById(R.id.switch_auto_login)
        // The stored credential is filled in automatically: the operator is
        // changing a password they already set, so retyping the current one is
        // busywork. The field still shows masked text and keeps its show/hide
        // toggle, so a passer-by cannot read it off the screen.
        currentPasswordInput.setText(passwordStore.password)
        // The switch shows what is stored, not what the app will do: it can be
        // on while no credential has been typed yet, which is the state a fresh
        // install is in. isChecked is the toggle; hasCredential is the thing it
        // toggles.
        autoLoginSwitch.isChecked = passwordStore.autoLogin
        autoLoginSwitch.setOnCheckedChangeListener { _, checked ->
            passwordStore.autoLogin = checked
        }
        // The dashboard's own Display preference, read and written through the
        // gateway's settings row. The switch renders from the local copy so it
        // can say what it is before the first load resolves, and the listener
        // writes the tap straight to the server: the dashboard reads the same
        // key, so both surfaces agree without a WebView in between.
        displayPrefs = DashboardDisplayPrefs(
            requireContext(),
            DashboardSettingsStore(ApiClient(requireContext())),
            viewLifecycleOwner.lifecycleScope,
        )
        advancedSettingsSwitch = view.findViewById(R.id.switch_advanced_settings)
        advancedSettingsSwitch.isChecked = displayPrefs.advancedSettingsVisible
        advancedSettingsSwitch.setOnCheckedChangeListener { _, checked ->
            displayPrefs.set(checked)
        }

        val channels = arrayOf(
            UpdateConfig.CHANNEL_STABLE,
            UpdateConfig.CHANNEL_EXPERIMENTAL,
        )
        channelInput.setAdapter(
            ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1, channels),
        )
        channelInput.setText(updateConfig.channel, false)
        // A channel pick has to be persisted the moment it is made. The two
        // update buttons read the channel back out of `UpdateConfig`, so a
        // choice that only lived in the dropdown text was a choice the checker
        // never saw - picking "experimental" and tapping "check" still queried
        // the stable feed, which is why switching channels appeared to do
        // nothing. Saving on selection and on dismiss covers both the tap on a
        // dropdown item and a typed value followed by pressing a button.
        channelInput.setOnItemClickListener { _, _, _, _ -> persistChannel() }
        channelInput.setOnDismissListener { persistChannel() }

        checkUpdateButton.setOnClickListener { checkForUpdate() }
        updateBinaryButton.setOnClickListener { updateBinary() }

        // Database location. The gateway keeps its SQLite file, its log and its
        // token files in one directory; the operator chooses which. Each saved
        // entry is a row; "Add folder…" opens the system picker and the grant is
        // kept, so a re-pick needs no second round trip.
        dataDirList = view.findViewById(R.id.data_dir_list)
        addDataDirButton = view.findViewById(R.id.button_add_data_dir)
        restoreLocationButton = view.findViewById(R.id.button_restore_location)
        dataDirFilter = view.findViewById(R.id.data_dir_filter)
        dataDirFilterCount = view.findViewById(R.id.data_dir_filter_count)
        dataDirFilter.addTextChangedListener(afterTextChanged {
            // The query is kept in a field rather than read back from the box:
            // buildDataDirRows runs on add, remove and switch as well as on
            // typing, and a rebuild must not lose what was typed.
            dataDirQuery = dataDirFilter.text?.toString().orEmpty()
            buildDataDirRows()
        })
        backupDbButton = view.findViewById(R.id.button_backup_db)
        restoreDbButton = view.findViewById(R.id.button_restore_db)
        dataDirStatus = view.findViewById(R.id.data_dir_status)
        dataDirStore = DataDirStore(requireContext())
        buildDataDirRows()
        addDataDirButton.setOnClickListener {
            // A dismissed picker adds nothing: the entry is written only once a
            // folder comes back from the picker. `restoringLocations` is
            // cleared here rather than set: the ordinary tap means "use this
            // folder", and leaving the flag set from an earlier restore would
            // make the next ordinary pick silent about a location the
            // operator meant to switch to.
            restoringLocations = false
            dataDirPicker.launch(null)
        }
        // Putting a saved location back on the list is a different gesture from
        // picking a new one, and it needs its own door because the picker cannot
        // tell them apart: both arrive as a tree URI. Without this, the only way
        // to restore a row is "Add folder", which takes the active mark off the
        // folder the gateway is running from - the exact damage this screen is
        // supposed to let an operator repair.
        restoreLocationButton.setOnClickListener {
            restoringLocations = true
            dataDirPicker.launch(null)
        }
        // Export/Import, because the two operations highest on a first-time
        // operator's mind - move the database somewhere else, keep a copy before
        // something goes wrong - were the two this screen could not do. Both run
        // through the system picker so the destination is the operator's
        // choice, not a name this app invents.
        backupDbButton.setOnClickListener { backupExportLauncher.launch(DataDirBackup.suggestedName()) }
        restoreDbButton.setOnClickListener { restorePickLauncher.launch(arrayOf("*/*")) }
        // Startup and battery exemption moved to Home: both are gateway
        // lifecycle, not app preference. The operator who sets "start on boot"
        // or grants a battery exemption is thinking about keeping the gateway
        // up, which is Home's job to answer.
        view.findViewById<Button>(R.id.button_change_password).setOnClickListener { changePassword() }
        view.findViewById<Button>(R.id.button_reset_password).setOnClickListener { resetPassword() }

        themeController = ThemeController(requireContext())
        themeInput = view.findViewById(R.id.input_theme)
        // Theme is a dropdown over the same closed set the channel selector
        // uses, rather than a stack of radio buttons. The labels are the
        // display names; mapping back to the controller's mode goes through
        // the same closed array so a label and a mode cannot drift apart.
        val themeChoices = listOf(
            ThemeController.MODE_SYSTEM to getString(R.string.theme_system),
            ThemeController.MODE_LIGHT to getString(R.string.theme_light),
            ThemeController.MODE_DARK to getString(R.string.theme_dark),
        )
        themeInput.setAdapter(
            ArrayAdapter(
                requireContext(),
                android.R.layout.simple_list_item_1,
                themeChoices.map { it.second },
            ),
        )
        // Show the current mode's label before the first dropdown opens.
        themeInput.setText(
            themeChoices.firstOrNull { it.first == themeController.mode }?.second
                ?: getString(R.string.theme_system),
            false,
        )
        themeInput.setOnItemClickListener { _, _, position, _ ->
            val (mode, label) = themeChoices[position]
            if (mode == themeController.mode) return@setOnItemClickListener
            themeController.mode = mode
            // Applies the mode to this process, which recreates every resumed
            // activity — the only way a theme change reaches surfaces already
            // inflated with the old palette.
            themeController.apply()
            // The activity recreation above restarts this fragment; the field
            // text write is only reached when the mode did not actually
            // change, in which case keep the field honest with the label the
            // operator just picked.
            themeInput.setText(label, false)
            view.findViewById<TextView>(R.id.theme_note).text = themeController.dashboardThemeNote()
        }
        attachDashboardSettings()
        return root
    }

    /**
     * Adds the dashboard's own settings below the gateway's.
     *
     * The dashboard is the source of truth for these fields: the screen reads
     * them over `GET /api/settings` and writes them with `PUT /api/settings`, so
     * an edit made on a desktop dashboard and one made here land on the same
     * row and the last write wins. Nothing is cached locally, which is what
     * keeps the two surfaces from disagreeing — there is no second copy to fall
     * out of date.
     *
     * Appended rather than inflated into its own screen because these are the
     * gateway's settings, not a separate feature: the operator scrolling for
     * the bind host should find the token savers in the same list.
     */
    private fun attachDashboardSettings() {
        val host = root.findViewById<LinearLayout>(R.id.settings_container)
        dashboardSettings = DashboardSettingsSection(
            activity = requireContext(),
            scope = viewLifecycleOwner.lifecycleScope,
            store = DashboardSettingsStore(ApiClient(requireContext())),
            // Outside the ScrollView that holds the rows: the form is 69 rows,
            // and Save has to be on screen when a field near the top is edited.
            barHost = root.findViewById(R.id.settings_save_bar),
            // The security toggles draw into the password card at the top of
            // the screen, where they are the first thing an operator reads,
            // rather than at the tail of this form.
            securityHost = root.findViewById(R.id.dashboard_security_container),
        )
        host.addView(dashboardSettings.view)
        dashboardSettings.start()
    }

    /**
     * Writes the address the operator typed, and restarts the gateway when it
     * is already running.
     *
     * The restart is the point of the button: a host or port change only takes
     * effect on the next boot, so writing one while the gateway runs would
     * leave the dashboard answering on the old address with no sign that
     * anything had been written. Restarting is what the operator asked for by
     * pressing Set after editing a field.
     *
     * Home paints the in-flight state, not this screen: the restart is a
     * background stop-then-start and the "restarting" row belongs to the status
     * hero and its poller, which follow the gateway wherever it was started
     * from.
     */
    private fun save() {
        val problem = validate()
        if (problem != null) {
            Toast.makeText(requireContext(), problem, Toast.LENGTH_LONG).show()
            return
        }
        val wasRunning = GatewayService.isRunning()
        val config = GatewayConfig(requireContext())
        // Port only: the host is left exactly as it was. A wildcard bind stays
        // wildcard and a loopback bind stays loopback, so pressing Set after a
        // port edit never silently changes who can reach the gateway - the one
        // consequence the removed host switch used to carry with it.
        config.port = portInput.text.toString().trim()
        if (wasRunning) GatewayService.restart(requireContext())
        Toast.makeText(
            requireContext(),
            if (wasRunning) getString(R.string.bind_set_restarting) else getString(R.string.bind_address_set),
            Toast.LENGTH_SHORT,
        ).show()
        bindPortPill.text = config.portOrDefault().toString()
        refreshValidation()
    }

    /**
     * Returns a message describing why the current values cannot be used, or
     * null when they can. Kept in one place so the live check and the save
     * check cannot disagree.
     */
    private fun validate(): String? {
        val port = portInput.text.toString().trim()
        if (port.isNotEmpty()) {
            val parsed = port.toIntOrNull()
                ?: return "Port must be a number."
            if (parsed !in 1024..65535) {
                return "Port must be between 1024 and 65535 — lower ports need root, which an app cannot have."
            }
        }
        // No host check: the host is not written here any more, so there is nothing
        // on this screen to validate. The port range is the whole rule.
        return null
    }

    private fun refreshValidation() {
        val problem = validate()
        validationText.visibility = if (problem == null) View.GONE else View.VISIBLE
        validationText.text = problem ?: ""
        // The Set button is always present: it is the only way to apply a
        // changed host or port, and hiding it until the fields differ left the
        // card with no affordance the first time the operator read it. It goes
        // inert only while the values are invalid, where a tap could not be
        // acted on.
        saveButton.isEnabled = problem == null
    }

    override fun onResume() {
        super.onResume()
        // The dashboard's Display preference is the dashboard's own: the
        // operator may have flipped it there while this screen was
        // backgrounded, and a switch that still showed the app's last write
        // would be a control lying about what the other surface is set to.
        if (::displayPrefs.isInitialized) refreshDisplayPrefs()
        // Dashboard settings are read fresh on every resume: the dashboard on a
        // desktop can have changed them while this screen was backgrounded, and
        // a stale form saved back would overwrite that change.
        if (::dashboardSettings.isInitialized) dashboardSettings.reload()
        // Battery exemption is granted in a system dialog that takes the
        // operator out of this screen, so the state it changed is only
        // observable on the way back. Reading it here keeps the row honest
        // after the operator revokes it from system Settings.
        if (::permissionFlow.isInitialized) refreshBatteryExemption()
        // The connectors can be started or stopped from the dashboard or by
        // the gateway's own watchdog while this screen is backgrounded, and a
        // card that kept showing what it saw at open would let an operator
        // save a credential that was already live. A read, not a start: the
        // pickers are what create a tunnel here.
        reachability.refresh()
    }

    /**
     * Sends the operator to the system's battery-exemption dialog.
     *
     * Nothing is retried after the dialog: the state is re-read on every
     * resume, so the row shows the outcome without the app having to track
     * whether the operator said yes.
     */
    private fun requestBatteryExemption() {
        if (permissionFlow.isBatteryExempt()) {
            Toast.makeText(requireContext(), R.string.battery_exempt_granted, Toast.LENGTH_SHORT).show()
            return
        }
        runCatching { startActivity(permissionFlow.batteryExemptIntent()) }
            .onFailure { openBatterySettings() }
    }

    /** The app-details Settings page, where the exemption can be granted or revoked. */
    private fun openBatterySettings() {
        runCatching { startActivity(permissionFlow.batterySettingsIntent()) }
            .onFailure {
                Toast.makeText(requireContext(), R.string.battery_settings_unavailable, Toast.LENGTH_LONG).show()
            }
    }

    /**
     * Reports the current exemption state, which the system owns.
     *
     * Read live rather than cached: the operator can revoke it from system
     * Settings at any time, and a cached "exempt" would have this row promising
     * the gateway survives while the platform is killing it.
     */
    private fun refreshBatteryExemption() {
        val exempt = permissionFlow.isBatteryExempt()
        batteryExemptStatus.text = getString(
            if (exempt) R.string.battery_exempt_granted else R.string.battery_exempt_denied,
        )
        batteryExemptButton.setText(
            if (exempt) R.string.battery_exempt_settings else R.string.battery_exempt_action,
        )
    }

    /**
     * Re-reads the stored display preference into the switch.
     *
     * The dashboard writes the same setting on its own toggle, so the native
     * row is a reader as well as a writer. Without this, an operator who
     * turned the setting on in the dashboard would come back to a switch that
     * still said off, and the next native toggle would flip it back.
     */
    private fun refreshDisplayPrefs() {
        displayPrefs.load { value ->
            view?.post {
                if (!::advancedSettingsSwitch.isInitialized) return@post
                advancedSettingsSwitch.isChecked = value
            }
        }
    }

    /** The dashboard's own settings section, added below the gateway's. */
    internal lateinit var dashboardSettings: DashboardSettingsSection
        private set

    /**
     * Persists the channel dropdown's current text.
     *
     * Replaces the dead `save()` that nothing called: the channel is now
     * written the moment the operator picks one (see the listeners on
     * `channelInput`), so the update checkers read the channel the operator
     * actually chose.
     *
     * Only a value that names a real channel is stored. The dropdown is a
     * `AutoCompleteTextView`, so it accepts free text, and an arbitrary string
     * would make [UpdateConfig.accepts] fall back to its conservative
     * "stable" answer - silently hiding experimental builds from someone who
     * asked for them. An unrecognised entry keeps the stored channel instead
     * of corrupting it.
     */
    private fun persistChannel() {
        val entered = channelInput.text.toString().trim()
        val channel = when (entered) {
            UpdateConfig.CHANNEL_STABLE, UpdateConfig.CHANNEL_EXPERIMENTAL -> entered
            // Empty or unrecognised: leave the stored value alone rather than
            // writing a blank over it. Reading the stored channel back into the
            // field restores what the dropdown last showed.
            else -> return restoreChannel()
        }
        if (channel != updateConfig.channel) {
            updateConfig.channel = channel
            Toast.makeText(requireContext(), R.string.settings_saved, Toast.LENGTH_SHORT).show()
        }
    }

    /** Puts the stored channel back in the field after a rejected edit. */
    private fun restoreChannel() {
        channelInput.setText(updateConfig.channel, false)
    }
    /**
     * Reveals the save bar only while there is something unsaved.
     *
     * Compared against the persisted configuration rather than a dirty flag,
     * because a dirty flag would have to be set and cleared from every field
     * and would go stale the moment a value was restored. This also stays correct
     * when a field is edited back to what it already was: the bar disappears,
     * which is the honest answer.
     */

    /**
     * Asks the release feed whether a newer build exists on the current channel.
     *
     * The version compared is the one baked into this APK at build time, not the
     * package's `versionName`: the Go binary carries the `-exp` marker that
     * decides which channel a build belongs to, and the two would otherwise
     * disagree.
     *
     * The install itself is deliberately not automatic. A new APK replaces this
     * one, which means the gateway restarts and every in-flight stream drops, so
     * the operator is asked first with the release notes in front of them.
     */
    private fun checkForUpdate() {
        checkUpdateButton.isEnabled = false
        updateStatus.text = getString(R.string.update_checking)
        val current = BuildConfig.GATEWAY_VERSION

        viewLifecycleOwner.lifecycleScope.launch {
            val result = InAppUpdater(requireContext()).check(current)
            if (view == null) return@launch
            checkUpdateButton.isEnabled = true
            when (result) {
                is UpdateCheck.UpToDate ->
                    updateStatus.text = getString(R.string.update_up_to_date, current)
                is UpdateCheck.NoApkOnThisChannel ->
                    updateStatus.text = if (result.gatewayOnly != null) {
                        getString(
                            R.string.update_no_apk_gateway_only,
                            result.channel,
                            result.gatewayOnly,
                        )
                    } else {
                        getString(
                            R.string.update_no_apk,
                            result.channel,
                            result.newestOnChannel,
                        )
                    }
                is UpdateCheck.Failed ->
                    updateStatus.text = getString(R.string.update_check_failed, result.reason)
                is UpdateCheck.BinaryOnly -> {
                    pendingBinary = result
                    updateBinaryButton.visibility = View.VISIBLE
                    val sizeMb = result.sizeBytes / 1_000_000.0
                    updateStatus.text = buildString {
                        append(getString(R.string.update_binary_title, result.version))
                        if (result.sizeBytes > 0) append(" (%.1f MB)".format(sizeMb))
                    }
                }
                is UpdateCheck.Available -> {
                    pendingBinary = null
                    updateBinaryButton.visibility = View.GONE
                    offerUpdate(result)
                }
            }
        }
    }


    private fun offerUpdate(update: UpdateCheck.Available) {
        val sizeMb = update.sizeBytes / 1_000_000.0
        updateStatus.text = buildString {
            append(getString(R.string.update_apk_available, update.version))
            if (update.sizeBytes > 0) append(" (%.1f MB)".format(sizeMb))
            append(".\n")
            if (update.sha256 == null) {
                append("\n\n")
                append(getString(R.string.update_apk_body_no_checksum))
            }
        }
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.update_apk_title, update.version))
            .setMessage(
                buildString {
                    append(update.notes.take(1200))
                    append("\n\n")
                    append(getString(R.string.update_apk_body_restart))
                },
            )
            .setPositiveButton(R.string.update_action_install) { _, _ ->
                installUpdate(update)
            }
            .setNegativeButton(R.string.update_action_later, null)
            .show()
    }

    private fun installUpdate(update: UpdateCheck.Available) {
        updateStatus.text = getString(R.string.update_downloading, update.version)
        viewLifecycleOwner.lifecycleScope.launch {
            val outcome = InAppUpdater(requireContext())
                .downloadAndInstall(update.downloadUrl, update.sha256)
            if (view == null) return@launch
            updateStatus.text = outcome.fold(
                onSuccess = { "Installer opened. Confirm it to finish." },
                onFailure = { "Install failed: ${it.message}" },
            )
        }
    }

    /**
     * Stages the gateway binary a binary-only release carries, then restarts.
     *
     * Confirmed first, like the APK install: the binary the next start runs is
     * not the one this APK shipped, and the operator has to have agreed to
     * that before it happens. Unlike the APK install there is no system prompt
     * afterwards, which is exactly why the confirmation is here.
     *
     * The restart is deliberate rather than left for the next launch: a staged
     * binary and a running one that differ is the state where an operator reads
     * "staged" on one screen and a version string on another and cannot tell
     * which is true.
     */
    private fun updateBinary() {
        val update = pendingBinary ?: return
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.update_binary_title, update.version))
            .setMessage(getString(R.string.update_binary_body_restart))
            .setPositiveButton(R.string.update_action_install) { _, _ ->
                updateBinaryButton.isEnabled = false
                updateStatus.text = getString(R.string.update_binary_downloading, update.version)
                val appContext = requireContext().applicationContext
                viewLifecycleOwner.lifecycleScope.launch {
                    // The crash this guards: downloadAndStageBinary's inner
                    // runCatching swallows the CancellationException a destroyed
                    // view raises, so the coroutine resumed past the rotation
                    // and GatewayService.restart(requireContext()) threw on a
                    // detached fragment.
                    val outcome = InAppUpdater(appContext).downloadAndStageBinary(update)
                    val aftermath = stagedBinaryAftermath(view != null, outcome.isSuccess)
                    if (aftermath.restart) GatewayService.restart(appContext)
                    if (!aftermath.draw) return@launch
                    updateBinaryButton.isEnabled = true
                    updateStatus.text = outcome.fold(
                        onSuccess = {
                            pendingBinary = null
                            updateBinaryButton.visibility = View.GONE
                            getString(R.string.update_binary_staged, update.version)
                        },
                        onFailure = { getString(R.string.update_binary_failed, it.message) },
                    )
                    if (outcome.isSuccess) GatewayService.restart(appContext)
                }
            }
            .setNegativeButton(R.string.update_action_later, null)
            .show()
    }



    /**
     * Rotates the dashboard password through the gateway's own login endpoint.
     *
     * There is no separate change-password route: `POST /api/auth/login` accepts
     * a `newPassword` next to the current one and performs the rotation as part
     * of the same successful login. Sending the current password is what makes
     * this work whether or not one has been set - the server falls back to
     * `INITIAL_PASSWORD` or the default when the stored hash is empty.
     */
    private fun changePassword() {
        val current = currentPasswordInput.text.toString()
        val newPassword = newPasswordInput.text.toString()
        // No length floor. The gateway has none: changeDashboardPassword takes
        // the new password straight to bcrypt, and the dashboard's own form
        // enforces six. An eight-character minimum here was this app inventing a
        // rule, and the effect was a password the gateway would accept being
        // refused by the screen that was supposed to set it. An empty one is
        // still refused, because the gateway rejects it and the error it
        // returns would read like a wrong current password.
        if (newPassword.isEmpty()) {
            passwordStatus.setText(R.string.password_empty)
            return
        }
        passwordStatus.text = getString(R.string.password_changing)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = DashboardAuthClient(requireContext()).changePassword(current, newPassword)
            if (view == null) return@launch
            when (result) {
                is DashboardAuthClient.Result.Done -> {
                    passwordStatus.text = getString(R.string.password_changed)
                    // The rotation is the only moment the app learns a password
                    // that works, so it is the only moment it stores one. A
                    // credential written from anywhere else would be one the
                    // gateway has not confirmed.
                    if (passwordStore.autoLogin) passwordStore.remember(newPassword)
                    // The current-password field now holds the newest working
                    // credential, so a second change starts from the live one
                    // rather than the one that has just been retired.
                    currentPasswordInput.setText(newPassword)
                    newPasswordInput.text.clear()
                }
                is DashboardAuthClient.Result.Rejected ->
                    passwordStatus.text = result.message
                is DashboardAuthClient.Result.Unreachable ->
                    passwordStatus.text = getString(R.string.password_unreachable, result.reason)
            }
        }
    }

    /**
     * Runs the password reset as the gateway's own CLI does: Settings → Reset
     * Password to Default.
     *
     * The transcript is the interface, not a log of one. The operator's real
     * question after a forgotten password is "which credential is live now",
     * and a terminal that names the command, runs it, and states the fallback
     * answers it without a guess. Every line is appended only as the step it
     * describes actually happens, so what the screen says is the state of the
     * call.
     *
     * The gateway deletes the stored bcrypt hash, which returns
     * `verifyDashboardPassword` to its no-password state: `INITIAL_PASSWORD`
     * when one is set, otherwise the default this app passes to every instance
     * it launches. The app does not choose the credential and must not pretend
     * to - it reports whichever the gateway confirms.
     *
     * The instance is the running one, not the first in the list: a panel with
     * two gateways open reset the first one's password while the operator was
     * reading the second one's status, so the row is aimed at the gateway
     * whose dashboard the operator is actually signed into.
     */
    private fun resetPassword() = showResetCli()

    /**
     * The terminal for the reset. One dedicated action; Run performs it and
     * Close never does.
     */
    private fun showResetCli() {
        // A local client rather than a field: the reset runs once from a
        // dialog, and holding a DashboardApi for the whole fragment's life
        // would be a dependency the page does not otherwise need.
        //
        val resetApi = DashboardApi(requireContext())
        val view = layoutInflater.inflate(R.layout.dialog_password_reset_cli, null)
        val dot = view.findViewById<View>(R.id.reset_dot)
        val transcript = view.findViewById<TextView>(R.id.reset_transcript)
        val scroll = view.findViewById<ScrollView>(R.id.reset_scroll)
        val run = view.findViewById<MaterialButton>(R.id.reset_run)
        val close = view.findViewById<MaterialButton>(R.id.reset_close)

        val lines = mutableListOf<String>()
        fun append(line: String) {
            lines += line
            transcript.text = lines.joinToString("\n")
            // The newest line is the one being acted on, so it is the one the
            // operator must not have to scroll to find.
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }

        append(getString(R.string.password_reset_cli_step_settings))
        append(getString(R.string.password_reset_cli_step_run))
        append(getString(R.string.password_reset_cli_step_confirm))

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setView(view)
            .create()

        run.setOnClickListener {
            run.isEnabled = false
            run.text = getString(R.string.password_resetting)
            append(getString(R.string.password_reset_cli_step_gateway))
            viewLifecycleOwner.lifecycleScope.launch {
                val outcome = resetApi.resetPassword()
                if (view == null) return@launch
                when (outcome) {
                    is ApiClient.Result.Ok -> {
                        dot.setBackgroundResource(R.drawable.bg_status_dot_ok)
                        append(getString(R.string.password_reset_cli_ok))
                        append(getString(R.string.password_reset_cli_next))
                        // The default password is now the live one, so any
                        // stored credential is one the gateway would reject.
                        // Keeping it would spend a login attempt discovering
                        // that, and a second one confirming it.
                        passwordStore.clear()
                        // The transcript lives in a dialog the operator can
                        // dismiss, and the reset is the one action on this
                        // screen that cannot be undone - so the result is
                        // surfaced as a toast too, and logged, rather than
                        // living only in a window that closes.
                        Toast.makeText(
                            requireContext(),
                            R.string.password_reset_toast_ok,
                            Toast.LENGTH_LONG,
                        ).show()
                        AppLog.i(
                            LOG_TAG,
                            "password reset: gateway accepted, stored credential cleared",
                        )
                    }
                    else -> {
                        dot.setBackgroundResource(R.drawable.bg_status_dot_error)
                        val why = (outcome as? ApiClient.Result.Refused)?.message
                            ?: getString(R.string.password_reset_needs_gateway)
                        append(getString(R.string.password_reset_cli_failed, why))
                        Toast.makeText(
                            requireContext(),
                            getString(R.string.password_reset_toast_failed, why),
                            Toast.LENGTH_LONG,
                        ).show()
                        AppLog.w(LOG_TAG, "password reset failed: $why")
                    }
                }
                run.isEnabled = true
                run.text = getString(R.string.action_reset_password)
            }
        }
        close.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun afterTextChanged(block: () -> Unit): TextWatcher {
        return object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = block()
        }
    }

    /**
     * How many rows the list takes before it grows a scroll container and a
     * search box.
     *
     * Three, not one, because four rows are where a list starts to be a thing
     * an operator reads rather than glances at: at three every folder is still
     * on screen at once, and both the scrollbar and the search field would be
     * furniture nobody uses. Past three the rows stop all being visible, and
     * the two controls start paying for themselves.
     *
     * Counted against the rows actually drawn - the app-storage row included,
     * since it is a row like any other - not against the entries in the store.
     */
    private val DATA_DIR_SCROLL_THRESHOLD = 3

    /**
     * The ceiling for the location list, in dp.
     *
     * Four rows plus the app-storage row is what the threshold reaches, and a
     * box that held every one of them would take half the card this screen
     * ships - the password, startup, updates and appearance sections all live
     * below it. 240dp shows about four rows with a partial fifth, which reads
     * as "there is more" without spending the screen on it.
     */
    private val DATA_DIR_MAX_HEIGHT_DP = 240

    /**
     * Draws every saved location, with the active one promoted to the top.
     *
     * Rebuilt from the store on every call rather than updated in place, because
     * the list is the whole surface: an operator who just added a folder needs to
     * see it selected, and an operator who deleted one needs it gone. The rows
     * are also the only place a location can be switched, so each row's click
     * makes that location the gateway's default for the next start.
     *
     * Active first, then the rest by recency of use: the entry an operator just
     * picked is the one they are looking for, and with twenty folders in the list
     * it would otherwise be the last row on the screen. The active row goes top
     * because "which one is the gateway using" is the first question this card
     * gets asked, and below it the order answers the second - "which of these
     * have I actually touched" - which is what makes thinning a long list a
     * decision rather than a guess.
     */
    private fun buildDataDirRows() {
        dataDirList.removeAllViews()
        val entries = dataDirStore.entries()
        // The app-private folder is always listed, not only on a fresh install.
        // It is not a stored entry, so it carries no remove gesture - a row that
        // could be removed would leave the gateway with nowhere to write - but
        // it has to be selectable, or an operator who picked a folder once can
        // never go back to one location: the row was only drawn when the list was
        // empty, which is exactly the case where it never needs to be tapped.
        dataDirList.addView(
            dataDirRow(
                null,
                requireContext().getString(R.string.data_dir_default),
                isActive = entries.none { it.active },
            ),
        )
        val active = entries.filter { it.active }
        val rest = entries.filterNot { it.active }
            .sortedWith(compareByDescending { it.lastUsedAt })
        var shown = 0
        (active + rest).forEach { entry ->
            // The filter hides rather than reorders: keeping the active row at
            // the top through a search is the difference between "the list
            // shrank" and "the gateway moved", and an operator who searched for
            // a folder they were about to switch to would read the wrong one.
            if (matchesQuery(entry)) {
                dataDirList.addView(dataDirRow(entry, entry.displayLabel(), entry.active))
                shown++
            }
        }
        // Counts what is on the screen, not what is stored. The threshold is a
        // statement about a list the operator reads, so the app-storage row that
        // is always there has to be part of it - and a search that leaves one
        // row on screen is a short list again, scrollbar or not.
        applyDataDirListMode(shown + 1)
        updateFilterCount(shown + 1, entries.size)
    }

    /**
     * Reports what the list is showing, when there is anything to report.
     *
     * Only written while a query is in the box, and only when it hides
     * something. An operator who typed a folder name and got two rows back has
     * no way to know whether those two are the whole list or two of seven, and
     * choosing one of them is choosing where the gateway keeps its database.
     */
    private fun updateFilterCount(visible: Int, total: Int) {
        val filterable = total + 1
        dataDirFilterCount.visibility =
            if (dataDirQuery.isNotBlank() && visible < filterable) View.VISIBLE else View.GONE
        if (dataDirFilterCount.visibility != View.VISIBLE) return
        dataDirFilterCount.text = getString(
            R.string.data_dir_filter_count,
            visible,
            filterable,
        )
    }

    /**
     * True when [entry] matches what the operator typed, always for an empty
     * query.
     *
     * Both the label and the path are searched: the label is what an operator
     * remembers ("Downloads") and the path is what makes two same-named folders
     * distinct, so a search that only saw the label would not be able to pick
     * between them.
     */
    private fun matchesQuery(entry: DataDirEntry): Boolean {
        if (dataDirQuery.isBlank()) return true
        val needle = dataDirQuery.trim().lowercase()
        return entry.displayLabel().lowercase().contains(needle) ||
            entry.path.lowercase().contains(needle)
    }

    /**
     * Gives the list its scroll container and search field when it is long
     * enough to need them, and takes them back when it is not.
     *
     * The rows stay in [dataDirList] either way - the container is its parent,
     * rebuilt here rather than left in the layout so a short list is not capped
     * at 240dp for no reason. This screen already holds 69 settings rows, so a
     * location list that grew without a ceiling would push everything below it
     * out of view.
     *
     * [rowCount] is what is on the screen, app-storage row included: the
     * threshold is a claim about a list an operator reads, so the row that is
     * always present is part of the claim.
     */
    private fun applyDataDirListMode(rowCount: Int) {
        val parent = dataDirList.parent as? ViewGroup
        val index = parent?.indexOfChild(dataDirList) ?: return
        val shouldCap = rowCount > DATA_DIR_SCROLL_THRESHOLD
        val alreadyCapped = dataDirList.parent is ScrollView
        val maxHeight = (DATA_DIR_MAX_HEIGHT_DP * resources.displayMetrics.density).toInt()

        if (shouldCap == alreadyCapped) {
            dataDirFilter.visibility = if (shouldCap) View.VISIBLE else View.GONE
            if (alreadyCapped) dataDirList.post { capListHeight(maxHeight) }
            return
        }
        // Cap, grow, or neither - the row list is detached and re-attached so
        // the list itself is never rebuilt and a search in progress survives.
        if (shouldCap) {
            parent.removeView(dataDirList)
            val scroll = ScrollView(requireContext()).apply {
                // The cap is applied to this container, not to the list inside
                // it: the list stays `wrap_content` so a short roster still
                // shrinks the box, and the box scrolls only when the rows would
                // otherwise run past the ceiling.
                layoutParams = dataDirList.layoutParams
                addView(dataDirList)
            }
            parent.addView(scroll, index)
            // Posted so it runs after the rows are measured: reading
            // `scroll.height` in the same pass reports the 0dp of a freshly
            // attached view, and a cap set from that reading never takes hold.
            scroll.post { capListHeight(maxHeight) }
            dataDirFilter.visibility = View.VISIBLE
        } else {
            val scroll = dataDirList.parent as? ScrollView ?: return
            val grandParent = scroll.parent as? ViewGroup ?: return
            val scrollIndex = grandParent.indexOfChild(scroll)
            scroll.removeView(dataDirList)
            grandParent.removeView(scroll)
            dataDirList.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            grandParent.addView(dataDirList, scrollIndex)
            dataDirFilter.visibility = View.GONE
        }
    }

    /**
     * Holds the scroll container at its ceiling when the rows ask for more.
     *
     * The row list inside it stays `wrap_content` - a shorter roster must still
     * shrink the container rather than leave a box of empty scroll - so the cap
     * is applied to the ScrollView, not to the list. Also called after a search
     * empties or shrinks the list, because the container was sized for the
     * unfiltered roster and would otherwise stay at its ceiling.
     */
    private fun capListHeight(maxHeight: Int) {
        val scroll = dataDirList.parent as? ScrollView ?: return
        val wanted = dataDirList.height.coerceAtMost(maxHeight)
        val params = scroll.layoutParams
        if (params.height != wanted) {
            params.height = wanted
            scroll.layoutParams = params
        }
    }

    /**
     * "Last used <ago>" for the third line of a saved location's row, or null
     * when the entry has never been the active one.
     *
     * Null rather than a placeholder: a row that has never been used has no date
     * to report, and a date that reads as never-while-other-rows-have-real-ones
     * is a third kind of row in a list of two kinds.
     */
    private fun lastUsedLabel(entry: DataDirEntry): String? {
        if (entry.lastUsedAt <= 0L) return null
        val elapsed = System.currentTimeMillis() - entry.lastUsedAt
        val minutes = elapsed / 60_000L
        val text = when {
            minutes < 1L -> getString(R.string.data_dir_used_just_now)
            minutes < 60L -> getString(R.string.data_dir_used_minutes, minutes.toInt())
            minutes < 60L * 24L -> getString(R.string.data_dir_used_hours, (minutes / 60L).toInt())
            minutes < 60L * 24L * 365L -> getString(
                R.string.data_dir_used_days,
                (minutes / (60L * 24L)).toInt(),
            )
            else -> getString(
                R.string.data_dir_used_years,
                (minutes / (60L * 24L * 365L)).toInt(),
            )
        }
        return getString(R.string.data_dir_used_prefix, text)
    }

    private fun dataDirRow(entry: DataDirEntry?, label: String, isActive: Boolean): View {
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 12.dp, 0, 12.dp)
            isClickable = true
        }
        // Only the text column is shown; the folder itself is the label, and a
        // monospace address under it identifies which of two same-named folders
        // this one is.
        val textColumn = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { weight = 1f }
        }
        row.addView(textColumn)

        val active = isActive
        textColumn.addView(TextView(requireContext()).apply {
            text = if (active) "• $label" else label
            // The active mark is the bullet, not the colour. Painting the
            // active row's label in the accent made it read as a heading
            // rather than one row of a list, and it was worst on the
            // app-storage row, which has no mono subtitle under it to give
            // the colour something to belong to. Same weight and colour as
            // every other row now: the bullet is the only difference.
            setTextColor(MaterialColors.getColor(row, android.R.attr.textColorPrimary))
            textSize = 14f
        })
        if (entry != null) {
            textColumn.addView(TextView(requireContext()).apply {
                text = entry.path
                textSize = 11f
                setTextColor(MaterialColors.getColor(row, android.R.attr.textColorSecondary))
                setTypeface(android.graphics.Typeface.MONOSPACE)
            })
            // A third line only when there is something to say. "Last used" is
            // the line that makes the ordering below the active row readable, and
            // the one an operator thinning the list needs before choosing which
            // row to press the menu button on.
            lastUsedLabel(entry)?.let { ago ->
                textColumn.addView(TextView(requireContext()).apply {
                    text = ago
                    textSize = 11f
                    setTextColor(
                        MaterialColors.getColor(row, android.R.attr.textColorSecondary),
                    )
                })
            }
        } else {
            // The app-storage row carries a subtitle too, so it is the same
            // two-line shape as every saved location rather than a lone loud
            // label. It is the resolved path, shown plainly: there is nothing
            // to disambiguate, but a row whose second line is missing reads as
            // a different kind of row inside the same list.
            val defaultDir = DataDirStore.fallbackDir(requireContext().filesDir)
            textColumn.addView(TextView(requireContext()).apply {
                text = defaultDir.absolutePath
                textSize = 11f
                setTextColor(MaterialColors.getColor(row, android.R.attr.textColorSecondary))
                setTypeface(android.graphics.Typeface.MONOSPACE)
            })
        }
        // Tapping an inactive row switches to it - and that is a *move*, not a
        // pointer change: the gateway's providers, API keys and usage history
        // live in the folder's own SQLite file, so starting against the new
        // folder empty would present an operator with a fresh dashboard and no
        // way back. The confirmation therefore names what moves, and the
        // install is copied before the active entry is rewritten.
        row.setOnClickListener {
            if (isActive) return@setOnClickListener
            // The app-storage row carries no entry, so it has no saved location
            // to switch through [confirmSwitch]: tapping it runs the default
            // path, which moves the data and re-lists the destination.
            if (entry == null) {
                switchToDefault()
                return@setOnClickListener
            }
            confirmSwitch(entry)
        }
        // A menu button, not a long-press. Long-press is unadvertised: nothing
        // on the screen says a row hides a third gesture, so an operator who
        // never discovers it cannot remove a location they added by mistake.
        // Swipe-to-delete was the other option, but a row that also swallows
        // taps is one where an accidental stroke looks identical to a
        // deliberate tap. A visible button announces the gesture, and the
        // confirmation dialog still makes the destructive choice unmistakable.
        // The app-storage row gets no button: it is not a saved entry, so there
        // is nothing to remove.
        if (entry != null) {
            row.addView(ImageView(requireContext()).apply {
                setImageResource(R.drawable.ic_nav_more)
                val tint = MaterialColors.getColor(row, android.R.attr.textColorSecondary)
                setColorFilter(tint)
                contentDescription = getString(R.string.data_dir_row_menu)
                setPadding(12.dp, 12.dp, 12.dp, 12.dp)
                isClickable = true
                isFocusable = true
                setOnClickListener { confirmRemove(entry) }
            })
        }
        return row
    }

    /**
     * Returns the gateway to the app-private folder, carrying the data along.
     *
     * Two things were wrong here before. The default row was only drawn when the
     * list was empty, so an operator who had picked a folder had no way to tap it
     * at all; and the copy went straight into the default folder, which on a
     * second visit already holds an older installation - one whose users, keys
     * and usage history the operator has already seen and may still want.
     *
     * So the destination is a fresh subfolder when the default already holds
     * data, and the data lands there. That keeps the older installation intact
     * instead of overwriting it, and the gateway starts against the newest one.
     */
    private fun switchToDefault() {
        // Reachable only while some saved entry holds the active mark; once the
        // default is in use there is nothing to switch away from.
        if (dataDirStore.entries().none { it.active }) return
        val context = requireContext()
        val from = dataDirStore.effectiveDir(context)
        val appStorage = DataDirStore.fallbackDir(context.filesDir)
        val to = if (DataDirMigrator.hasInstallation(appStorage)) {
            // The same destination naming [DataDirBackup] uses for its staging,
            // so the two features agree on what an "imported" folder looks like.
            File(appStorage.parentFile, "${appStorage.name}.restored-${System.nanoTime()}")
        } else {
            appStorage
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.data_dir_switch_title)
            .setMessage(
                if (DataDirMigrator.wouldMove(context, from, to)) {
                    getString(R.string.data_dir_switch_move, getString(R.string.data_dir_default))
                } else {
                    getString(R.string.data_dir_switch_empty, getString(R.string.data_dir_default))
                },
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.data_dir_switch_confirm) { _, _ ->
                runMigration(
                    from = from,
                    to = to,
                    label = getString(R.string.data_dir_default),
                    onSuccess = {
                        // The gateway resolves a data directory from a stored
                        // entry, so the folder the data landed in has to be one,
                        // or the next start falls back to the (now stale)
                        // app-storage default instead of reading what was just
                        // moved. A plain filesystem path, so it needs no grant.
                        dataDirStore.add(
                            label = getString(R.string.data_dir_default),
                            path = to.absolutePath,
                            isContentUri = false,
                        )
                    },
                )
            }
            .show()
    }

    /**
     * Asks before switching the active location, then moves the installation.
     *
     * [DataDirMigrator.migrate] runs against the gateway's own directories and
     * does its own file work, so it has to happen on a worker thread; nothing
     * here checks whether the gateway is up first, because a switch is only
     * reachable while this screen is showing and the restart that follows is
     * what picks the new folder up.
     */
    private fun confirmSwitch(entry: DataDirEntry) {
        val context = requireContext()
        val from = dataDirStore.effectiveDir(context)
        val to = entry.resolveDir(context)
        val moves = to != null && DataDirMigrator.wouldMove(context, from, to)
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.data_dir_switch_title)
            .setMessage(
                if (moves) {
                    getString(R.string.data_dir_switch_move, entry.displayLabel())
                } else {
                    getString(R.string.data_dir_switch_empty, entry.displayLabel())
                },
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.data_dir_switch_confirm) { _, _ ->
                switchLocation(entry, from, to)
            }
            .show()
    }

    private fun switchLocation(entry: DataDirEntry, from: File, to: File?) {
        if (to == null) {
            dataDirStatus.text = getString(R.string.data_dir_migrate_failed, "folder not reachable")
            return
        }
        runMigration(
            from = from,
            to = to,
            label = entry.displayLabel(),
            onSuccess = { dataDirStore.setActive(entry.id) },
        )
    }

    /**
     * Copies the installation at [from] into [to] on a worker thread, then runs
     * [onSuccess] only if the copy is whole.
     *
     * One path for every switch, so the invariant is written once: an entry is
     * never marked active before the data it points at is there. Reversing that
     * order would point the gateway at an empty folder and present the operator
     * with a fresh dashboard while their data sat in the folder they left.
     *
     * The source is deleted after a successful copy, not before it, so a copy
     * that fails halfway leaves the original in place to retry from.
     */
    private fun runMigration(
        from: File,
        to: File,
        label: String,
        onSuccess: () -> Unit,
    ) {
        val context = requireContext()
        dataDirStatus.text = getString(R.string.data_dir_migrating, label)
        viewLifecycleOwner.lifecycleScope.launch {
            // The gateway is stopped before anything is copied and started again
            // after. Copying a live SQLite database is the one thing the migrator
            // documents as forbidden: the `-wal` sidecar is part of the current
            // state, so a copy taken while writes are in flight produces a file
            // that opens but is corrupt. The caller used to run the copy against
            // a running gateway, which is how a switch destroyed data instead of
            // moving it.
            val wasRunning = GatewayService.isRunning()
            if (wasRunning) GatewayService.stop(context)
            // Wait for the port to stop answering rather than trusting the stop
            // call: `stop` only asks the child to drain, and a probe that runs
            // while the listener is still up would report "migrated" over a
            // database that is still open.
            var drained = false
            for (attempt in 1..DRAIN_ATTEMPTS) {
                if (!GatewayProbe.answers(context)) { drained = true; break }
                delay(DRAIN_POLL_MS)
            }
            if (!drained) {
                // Do not copy anything. An un-drained gateway means the source
                // is still open, and a copy now is the corruption this whole
                // path exists to prevent.
                if (view != null) {
                    dataDirStatus.text = getString(R.string.data_dir_migrate_failed, "gateway still running")
                }
                if (wasRunning) GatewayService.start(context)
                return@launch
            }

            val result = withContext(Dispatchers.IO) { DataDirMigrator.migrate(from, to) }
            // The move is done either way; only the row redraw needs a view.
            if (view != null) {
                when (result) {
                    DataDirMigrator.Result.Moved -> {
                        onSuccess()
                        dataDirStatus.text = getString(R.string.data_dir_switched, label)
                        runCatching { from.deleteRecursively() }
                    }
                    DataDirMigrator.Result.NothingToMove -> {
                        onSuccess()
                        dataDirStatus.text = getString(R.string.data_dir_switched, label)
                    }
                    is DataDirMigrator.Result.Failed -> {
                        dataDirStatus.text = getString(R.string.data_dir_migrate_failed, result.reason)
                    }
                }
                buildDataDirRows()
            }
            // Started again last, so the child reads the directory the data just
            // moved into. A restart through GatewayService.restart would read the
            // stored entry this screen has already rewritten.
            if (wasRunning) GatewayService.start(context)
        }
    }

    /**
     * Asks what to do about a location before removing it.
     *
     * Three answers, because there are three different things an operator means
     * when they long-press a row: "stop showing me this", "merge it into what I
     * am using now", and "save a copy before it goes". Only the first used to
     * exist, and its dialog never said which location the active mark would move
     * to - so removing the active row was a blind switch.
     *
     * The folder itself is never deleted: a location the operator picked is
     * theirs, on storage this app does not own, and a row disappearing is
     * undoable in a way an `rm -rf` of a folder they chose is not.
     *
     * A [RemoveLocationDialog] rather than `MaterialAlertDialogBuilder.setItems`:
     * the builder's list was never drawn on device - the only control that
     * reached the screen was Cancel, so every one of the three answers was
     * unreachable. The dialog is a layout, so its rows exist because the layout
     * says they do.
     */
    private fun confirmRemove(entry: DataDirEntry) {
        val others = dataDirStore.entries().filterNot { it.id == entry.id }
        // The row the active mark will fall to once this one is gone. Named in
        // the dialog: an operator removing the active row is switching the
        // gateway whether they meant to or not, and should not have to guess
        // where it lands.
        val nextActive = others.firstOrNull { it.active }
            ?: others.firstOrNull()
        RemoveLocationDialog.newInstance(
            entry = entry,
            // Merging is only meaningful when there is somewhere to merge into,
            // and the entry is not the only one on the screen.
            canMerge = others.isNotEmpty() && entry.active == false,
            nextActiveLabel = nextActive?.displayLabel() ?: "",
        ).apply {
            onRemove = { removeEntryOnly(entry) }
            onMerge = { mergeIntoActive(entry) }
            onExport = { exportThenRemove(entry) }
        }.show(parentFragmentManager, "remove_location")
    }

    /** Drops the entry and its grant, leaving the folder and its data alone. */
    private fun removeEntryOnly(entry: DataDirEntry) {
        dataDirStore.remove(entry.id)
        releaseUriGrant(entry)
        buildDataDirRows()
        dataDirStatus.text = getString(R.string.data_dir_removed, entry.displayLabel())
    }

    /**
     * Merges this entry's data into the active location, then drops the entry.
     *
     * A merge rather than the copy-and-replace a switch performs: the operator's
     * intent with a second folder is usually "that old data belongs with what I
     * am using now", not "replace it". [DataDirMigrator] copies the whole
     * installation over the active one, which is what a merge is, while the
     * source dir is kept: the entry is gone but the folder the operator picked
     * is not deleted.
     */
    private fun mergeIntoActive(entry: DataDirEntry) {
        val context = requireContext()
        val active = dataDirStore.active() ?: return removeEntryOnly(entry)
        val from = entry.resolveDir(context) ?: return removeEntryOnly(entry)
        val to = active.resolveDir(context) ?: return removeEntryOnly(entry)
        if (!DataDirMigrator.wouldMove(context, from, to)) {
            // Nothing to carry over. Saying so beats silently removing a row the
            // operator expected to have merged.
            removeEntryOnly(entry)
            return
        }
        dataDirStatus.text = getString(R.string.data_dir_merging, entry.displayLabel())
        viewLifecycleOwner.lifecycleScope.launch {
            when (val result = withContext(Dispatchers.IO) { DataDirMigrator.migrate(from, to) }) {
                DataDirMigrator.Result.Moved -> {
                    removeEntryOnly(entry)
                    dataDirStatus.text = getString(
                        R.string.data_dir_merged,
                        entry.displayLabel(),
                        active.displayLabel(),
                    )
                }
                DataDirMigrator.Result.NothingToMove -> {
                    removeEntryOnly(entry)
                    dataDirStatus.text = getString(R.string.data_dir_removed, entry.displayLabel())
                }
                is DataDirMigrator.Result.Failed -> {
                    // The entry is kept: the merge did not happen, and removing
                    // the row would lose the last pointer to that folder.
                    dataDirStatus.text = getString(R.string.data_dir_merge_failed, result.reason)
                }
            }
            buildDataDirRows()
        }
    }

    /**
     * Writes an archive before dropping the entry.
     *
     * The export runs through the system picker, so the operator chooses where
     * the copy goes, and the row is removed only after the archive exists -
     * which is the whole reason this option exists. A failed export leaves the
     * entry alone.
     */
    private fun exportThenRemove(entry: DataDirEntry) {
        pendingExportRemove = entry
        backupExportLauncher.launch(DataDirBackup.suggestedName())
    }

    /**
     * Drops the persisted SAF grant for a removed entry.
     *
     * Without this the grant outlives the row it belonged to: a folder an
     * operator removed from this list keeps its read/write permission to the
     * app for as long as the app is installed. Releasing is best-effort - a
     * grant the system already dropped is not an error worth reporting.
     */
    private fun releaseUriGrant(entry: DataDirEntry) {
        if (!entry.isContentUri) return
        runCatching {
            requireContext().contentResolver.releasePersistableUriPermission(
                Uri.parse(entry.path),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
    }

    /**
     * Writes the active folder's database to [uri] on a worker thread.
     *
     * The stream is owned by the content resolver, not passed in open: closing
     * a stream this method never opened would make the two halves disagree about
     * who holds the handle, and a half-flushed archive is the one failure mode
     * this cannot recover from silently.
     */
    private fun exportDatabase(uri: Uri) {
        val context = requireContext()
        val dbDir = dataDirStore.effectiveDir(context)
        dataDirStatus.text = getString(R.string.data_dir_exporting)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        DataDirBackup.export(dbDir, out)
                    } ?: DataDirBackup.Result.Failed("no output stream")
                }.getOrElse { DataDirBackup.Result.Failed(it.message ?: it.javaClass.simpleName) }
            }
            if (view == null) {
                // The archive is written either way; only the row bookkeeping
                // is left behind, and the row it described is gone anyway.
                return@launch
            }
            when (result) {
                is DataDirBackup.Result.Exported -> {
                    dataDirStatus.text = getString(R.string.data_dir_exported)
                    Toast.makeText(context, R.string.data_dir_exported, Toast.LENGTH_SHORT).show()
                    // The row "export, then remove" was waiting on is dropped
                    // here, not when the picker answered: the archive has to
                    // exist first, because that is what the operator was paying
                    // for with the wait.
                    pendingExportRemove?.let { removeEntryOnly(it) }
                }
                // An else rather than naming Failed: the archive is either written
                // whole or it is not, so "not written" is the whole failure case for
                // an export, and a new Result subtype should not require a change
                // here to stay correct.
                else -> dataDirStatus.text = getString(R.string.data_dir_export_failed, "storage unavailable")
            }
            pendingExportRemove = null
        }
    }

    /**
     * Asks before an import, then replaces the database.
     *
     * The confirmation is not ceremony: [DataDirBackup.restore] replaces the
     * live database, so a mis-tapped row would otherwise destroy a week of
     * usage history with no intermediate step. What the archive contains is
     * unknown to this screen, so the message says what is replaced rather than
     * claiming the import is safe.
     */
    private fun confirmRestore(uri: Uri) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.data_dir_restore_title)
            .setMessage(R.string.data_dir_restore_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.data_dir_restore_confirm) { _, _ -> restoreDatabase(uri) }
            .show()
    }

    private fun restoreDatabase(uri: Uri) {
        val context = requireContext()
        val dbDir = dataDirStore.effectiveDir(context)
        dataDirStatus.text = getString(R.string.data_dir_restoring)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        DataDirBackup.restore(input, dbDir)
                    } ?: DataDirBackup.Result.Failed("no input stream")
                }.getOrElse { DataDirBackup.Result.Failed(it.message ?: it.javaClass.simpleName) }
            }
            if (view == null) return@launch
            when (result) {
                DataDirBackup.Result.Restored -> {
                    dataDirStatus.text = getString(R.string.data_dir_restored)
                    Toast.makeText(context, R.string.data_dir_restored, Toast.LENGTH_SHORT).show()
                }
                is DataDirBackup.Result.Failed -> {
                    // Only this branch reads the reason: a restore that failed
                    // half-way is the case where the operator must be told what
                    // was wrong, and the live database is still intact.
                    dataDirStatus.text = getString(R.string.data_dir_restore_failed, result.reason)
                }
                // An export's outcome is not this method's business, but the
                // sealed interface is shared, so the compiler needs the branch.
                is DataDirBackup.Result.Exported -> Unit
            }
        }
    }

    /**
     * True while the operator is putting back locations the list lost.
     *
     * The picker cannot tell "I want to use this folder" from "put this row
     * back" - both arrive as a tree URI. This flag is what keeps the default
     * (`activate = true`) meaning "the operator picks, the gateway follows" on
     * every ordinary tap, while restoring a saved row leaves the entry the
     * gateway is already using exactly where it was.
     */
    private var restoringLocations = false

    private fun onDataDirPicked(uri: Uri?) {
        if (uri == null) return
        val kept = runCatching {
            requireContext().contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        if (kept.isFailure) {
            dataDirStatus.text = getString(R.string.settings_no_folder_access)
            return
        }
        val treeId = treeDocumentId(uri)
        val entry = dataDirStore.add(
            label = treeId,
            path = uri.toString(),
            isContentUri = true,
            // A restored row must not steal the active mark: the operator is
            // putting back what the list lost, and the gateway stays pointed
            // at the folder it is already using until they choose otherwise.
            activate = !restoringLocations,
        )
        buildDataDirRows()
        if (restoringLocations) {
            dataDirStatus.text =
                getString(R.string.data_dir_location_restored, entry.displayLabel())
        } else {
            dataDirStatus.text = getString(R.string.data_dir_switched, entry.displayLabel())
        }
        Toast.makeText(
            requireContext(),
            if (restoringLocations) {
                getString(R.string.data_dir_location_restored, entry.displayLabel())
            } else {
                getString(R.string.data_dir_switched, entry.displayLabel())
            },
            Toast.LENGTH_SHORT,
        ).show()
        restoringLocations = false
    }
}

/**
 * What the staged-binary path does once the download answers.
 *
 * The two outcomes are independent, and that is the whole point of extracting
 * them: the binary is staged either way, so the restart must happen whether or
 * not the fragment's view still exists, while the drawing must not. The
 * detached case used to reach `GatewayService.restart(requireContext())` —
 * `downloadAndStageBinary`'s inner `runCatching` swallows the cancellation a
 * destroyed view raises, so the coroutine resumed past the rotation and threw.
 * A pure decision is what keeps that ordering testable without a device.
 */
internal data class StagedBinaryAftermath(val restart: Boolean, val draw: Boolean)

internal fun stagedBinaryAftermath(attached: Boolean, staged: Boolean): StagedBinaryAftermath =
    StagedBinaryAftermath(restart = staged, draw = attached)
