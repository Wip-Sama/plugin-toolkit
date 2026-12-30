Version: 5.0.0
Date: 11-12-2026
Added:
	- Bundled the CLI (`plugin-toolkit` / `ptk`) inside Desktop installers and portable zip distributions (reusing the bundled JRE and `.portable` auto-detection)
	- Full-parity headless CLI covering plugins, capabilities, flows, background jobs, repositories, settings, diagnostics.
	- Time estimation for capabilities and flows
Changes:
	- Flow icon changes to something hopefully more representative [TODO]
	- Added experimental "slim" version of the application
Fixed:
	- Excessive amount of writes from the logger and possibility of losing some logs on crash
	- Minor application bottleneck/lags/bugs
Planned:
	- New installer/updater
	- Minor GUI cleanup and inconsictencies
----------------------------------------------------------------------------------------------------
Version: 4.2.0
Date: 11-12-2026
Added:
	- Support for Snap Layouts on windows
Changes:
	- New icons in the app bar
	- Trying to open multiple istances of the app will now open teh already open one, if multi istance is enabled it will start multiple istances (May be removed in the future)
	- Only a singular click needed to reopen the app from icon
	- Switched to material3 contextual menu
	- Updated execute menu for flows and capabilities
	- Updated the version selecto in the changelog menu
Fixed:
	- The settings would not update correctly teh theme upn switching it  
	- Double column sidebar could be made clip it's content by resizing it after it expanded
	- Sometimes the progress bar in teh job report card would stay stuck in animating mode even after the job completed
----------------------------------------------------------------------------------------------------
Version: 4.1.0
Date: 30-11-2026
Added:
	- Multiple theme generators
	- Added UiEvent.TreeNodeToggled, UiEvent.PageChanged, UiEvent.FilesPicked (with DynamicHostFileSystem access grants), and UiEvent.ColorChanged
	- Added NormalizedMorphShape, ToolkitSplitButton (SplitButtonLayout), ToolkitConnectedToggleGroup, ToolkitLoadingIndicator (morphing LoadingIndicator / ContainedLoadingIndicator), and ToolkitLinearProgressIndicator / ToolkitCircularProgressIndicator (wavy indicators)
	- SDUI universal modifier enhancements: ShapeRole (`cornerRadius`), native desktop tooltips (`UiModifier.tooltip`), and right-click context menus (`UiModifier.contextMenu`)
	- Enhanced TextNode (`selectable`, `maxLines`, `overflowEllipsis`) and ImageNode (`zoomable` lightbox viewer)
	- New high-priority SDUI nodes: RadioGroupNode, NumberInputNode, SearchBarNode, AccordionNode, and CodeBlockNode
	- Added SDUI ProgressBarStyle (STANDARD, WAVY, MORPHING_INDICATOR, CONTAINED_INDICATOR) and LoadingIndicatorNode
	- Added SDUI reusable ToolkitDataTable desktop component with sortable column headers, fixed/weighted column widths, keyboard row navigation, sticky header, and bidirectional scrollbars
	- Added SDUI structured data & rich control nodes: TableNode, FlowRowNode, KeyValueListNode, MarkdownTextNode, MultiSelectDropdownNode, and RangeSliderNode
	- Added SDUI workflow & picker components: TreeViewNode, FilePickerNode, ColorPickerNode, BreadcrumbsNode, PaginationNode, StepperNode, MenuNode, and scroll anchoring (`scrollToIndex`, `scrollToEdge`, `scrollRevision`) on ScrollableColumnNode and GridNode
	- Added SDUI expressive, date/time & media nodes: `FloatingToolbarNode`, `FabNode`, `FabMenuNode`, `SideSheetNode`, `DatePickerNode`, `TimePickerNode`, `ImageCompareNode`, and `MediaPlayerNode` with DSL builders and Pre-Composition AST sanitization
	- Added UiEvent.TableSorted, UiEvent.RangeChanged, and UiEvent.MultiOptionSelected with Pre-Composition AST sanitization
	- Added host `ToolkitFabMenu`, `ToolkitImageCompare`, `ToolkitMediaPlayer`, Material 3 `DatePicker` / `TimePicker`, `HorizontalFloatingToolbar` in `FlowFloatingAppBar` and `BoardNodeRenderer`, and restrained `MaterialShapes` accents
Changes:
	- Replaced duration-based tween animations with MotionScheme spring tokens across navigation sidebar, scaffold, cards, settings items, flow port sections, and job cards
	- Upgraded host AppTheme to MaterialExpressiveTheme with MotionScheme.expressive() (and StandardMotionScope override), 8-step Shapes, and Dual Baseline/Emphasized Desktop Typography
	- Migrated legacy TooltipArea and deprecated string Modifier.tooltip call sites across flow editor and plugin views to Material 3 TooltipBox
	- Standardized reusable host UI components (`ToolkitTreeView`, `ToolkitSearchBar`, `ToolkitAccordion`, `ToolkitConfirmDialog`, `ToolkitSideSheet`, `ToolkitStatusBadge`, `ToolkitEmptyState`) and added M3 `ToolkitTooltipBox`
	- Adopted Material 3 adaptive multi-pane scaffolds (`NavigableListDetailPaneScaffold` / `NavigableSupportingPaneScaffold`), `VerticalDragHandle` + `rememberPaneExpansionState`, `24.dp` partition spacers, `680.dp` form/prose max width, and `AppBarRow` / `TopAppBar(subtitle = ...)` across SettingsScreen, PluginManagerView, PluginRepoView, InteractiveToolsScreen, and FlowManagerView
	- Migrated AppScaffold and NavigationSidebar to WindowSizeClass-driven adaptive navigation (`NavigationSuiteScaffold` with `WideNavigationRailCollapsed` / `WideNavigationRailExpanded` / `ShortNavigationBarCompact`) with `24.dp` margins and `TooltipBox` toggle
	- HCT calculations being off in ColorPicker
------------------------------------------------------------------------
Version: 4.0.0
Date: 16-11-2026
Added:
	- Resume Flow, Restart Flow, and Pause Flow actions in Flow Runner view
	- Resuming and restarting paused flows is now fully supported across application restarts
	- Flow-only capabilities
	- Multi-selectable dropdown menus for Enum Collections/Lists/Sets with choices count validation (`minChoices`/`maxChoices`)
	- Convert system node explicit target type selection (`STRING`, `INT`, `DOUBLE`, `BOOLEAN`, `LONG`, `FLOAT`, or `AUTO` fallback)
	- String Merger system node (`string_merger` / `merge_string`) merging `Collection<String>` into a formatted String with delimiter, prefix, and suffix
	- Extract from string system node (`extract_from_string`) extracting regex patterns and capture groups into a list of strings
	- Lists filter system node (`list_filter`) slicing and filtering lists using Python-like slice syntax (e.g. x:y:z, single index, intervals)
	- List check system node (`list_check`) validating list lengths against min/max bounds, returning a boolean result and list output
	- Expanded Progress Reporting with rich display modes
	- Secondary Progress Bar support for capabilities and background action jobs
	- Resource Monitoring tracking peak memory, total memory, file I/O read/written bytes, and network throughput across capabilities and actions
	- Flow Capability Breakdown drawer to inspect individual executions and resource metrics when the same capability executes multiple times
	- Flow-level plugin safety locking preventing unload of plugins utilized in running flows
	- Visual "In Use" lock badge in Plugin Manager for plugins locked by active capability or flow jobs
	- Application close confirmation prompt when active background jobs are executing
  - Edit button in flow runner
  - Flow editor multi selection with ctrl
  - Simple crash detector
  - State preservation for crashed flow to allow for restarting them from the failed point
  - Job restart capability for ended jobs in the Job Dashboard and Job Result cards
  - Centralized single-source-of-truth flow execution locking via FlowExecutionGuard
  - VRam monitoring for jobs
  - Cpu utilization and core count monitoring
  - Time series monitoring for jobs (resource monitoring is now done constantly and kept)
  - Export flow as images to share your work /be wary that big flows may take a lto of resources to render in good quality
  - Multiple scratch disk support
  - Custom Plugins GUI implementation
Changes:
	- Node can now be focused by simply changing a value
  - Improved interactions with the flow editor, from trackpad to mouse (zoom is now handled with ctrl) panning can be done by scrolling
	- Relaxed rigid List assumptions across parameter validation, serialization, and node execution to generic `Collection` and `Iterable`
	- Migrated For and While system nodes to execute in-flow loops over connected downstream nodes for each variant (plugin enum, collections, or numeric ranges) without requiring external subflows
	- Updated Conditional node with `expected_value` input port to support value equality branching alongside boolean truthiness, with full selection, movement, and copy-paste support
  - When entering in a page that has a search bar it will be auto-focused to allow for fast search
  - ResumeState is now advanced by default
  - Delegated all flow execution, paused, and running queries across FlowRepository, FlowViewModel, and FlowEditorViewModel to FlowExecutionGuard
  - Made Flow max concurrency updates dynamic during active executions without triggering read-only graph locks
  - Flow Runner execution button remains active for launching concurrent runs up to configured limits
  - metric are now collected about job executions, they are promptly deleted when the job is deleted, and are not shared for now (just preparation work)
  - New and improved color picker (again)
Fixed:
  - FlowReadOnlyViolationException crash when adjusting flow concurrency during active runs
  - Progress bar vanishing during PauseRequested and Paused states
  - Deep pause handling in loops and subflows in FlowEngine
  - Updating the log level at runtime would not properly use the new level
  - Narrow Window Squishing & Row Growth in settings
  - Shortcut, Settings and many more spacing inconsistencies
  - Plugin Action Working Indicator spinning on a central point alongside itself
  - Nodes correctly prevent interacting with connections below them
  - Load system node now restricts semantic type to path/file, selects files instead of folders, and properly enforces custom extensions in UI and execution
  - Paused jobs no longer count towards max concurrent job execution limits (pause-requested jobs continue counting until fully stopped)
  - Moving connection midpoints on group borders no longer resizes unselected groups
  - Group resize gestures merge intermediate drag frames to prevent undo stack flooding and restore directly to the snapped grid
  - Ctrl+Clicking groups and labels properly toggles multi-selection without clearing previous selections
  - Selecting groups or labels on stationary click no longer instantly deselects on pointer release
Removed:
  - Verbose logging spam in the flow editor
  - Disable animations setting
----------------------------------------------------------------------------------------------------
Version: 3.0.0
Name: Packaged Timed Colors
Date: 27-09-2026
Added:
	- Plugins can now be compiled as standalone apps (the standalone version of the plugin can also be loaded by the app)
	- Advanced connections in flow manager
	- Different connections styles in flow editor (some of them are experimental, you will notice why)
	- Shortcut and Controls editor in settings
	- Labels and Groups in flow editor
	- Colors in flow editor
	- Toolbar in flow editor
Changes:
	- New font for the job terminal
Fixed:
	- Connection Detachment During Canvas Pan
	- When a capability definition changed without migration the flow still appeared valid even if it was not
  - Required parameters with default values in failed validation and required toggling on and off before proceeding
  - Expanding a collapsed node did not immediately re-render the connections until the cursor moved
  - fixed job limits not properly enforced
  - Selection box locking onto screen and detaching during canvas zoom
  - Box selection shortcut failing to trigger when remapped in Shortcut Manager
- Group contained connection points not updating dynamically during drag and failing to restore on undo/redo
Planned:
  - Scheduler to automatically start flows / capabilities at specific times
  - Scheduler plugin events, a plugin can now create events that can be used to trigger an event schedule (they do not start by themselves and need to be setup by the user)
  - ~~Rework again the color picker~~ (3.1.0)
----------------------------------------------------------------------------------------------------
Version: 2.1.0
Date: 10-09-2026
Added:
	- Flows can now have default values for their parameters
	- Flow system nodes can now have default values for their parameters
	- Flow/capability runner now shows a "set as default" button for the parameters
	- Setting to generate theme variants from accent color according to Material 3 Expressive guidelines
	- Added `ProcessWatcher` interface and `PluginContext.watchProcess(...)` API to monitor memory usage of external child processes (e.g. terminal commands, Python scripts)
	- Added separate "Peak Memory Usage" and "Total Memory Usage" metric chips with automatic native descendant process memory tracking
  - Filtering/Sorting capabilities to plugins and flows
  - Dynamic capability parameters
  - Advanced capability parameters
  - Hovering hover a node for a couple of seconds will highligth all it's connections
  - Added animations for node collapsing/expanding
  - Added controls information in the flow editor
Changes:
	- Refactored the update available menu
	- Improved plugin binary backwards compatibility with @JvmOverloads across API data classes
	- Refactored plugin source selector and added a way to switch to a new version of the plugin in a new repo is available
	- Restyled the application with Material 3 Expressive surface hierarchy and color engine
	- Restyled ExpressiveMenu and migrated all dropdown and context menus across the application to Material 3 Expressive (ToolkitDropdownMenu) with unconstrained width expansion
	- Reworked collapsible sidebar
	- Improved GUI scaling from step of 25% to step of 5%
  - Reduced minimum width so the application can live at half screen width
  - Flow editor board snapping is now more precise
  - Right click no longer delete connections
Fixed:
	- Plugins breaking with NoSuchMethodError across app updates when optional parameters are added to plugin-api models
	- PluginLoader now gracefully falls back to manifest.json when older plugin bytecode encounters static manifest linkage errors
	- Fixed plugin repository install/update/downgrade/reinstall actions allowing multiple clicks and enqueuing duplicate installations
	- Repository items now immediately show queued state upon click and display progress bar once installation starts
	- Fixed element clipping and overflow in rounded corners for ToolkitCard and custom dropdown menus
	- Plugin download would expire due to timeout
	- Fixes some strings formatting around the application
Planned:
	- Opt-In metricts share to populate some features automatically like estimated resource usages
----------------------------------------------------------------------------------------------------
Version: 2.0.2
Date: 05-09-2026
Added:
	- MaxLogLineLength setting to limit the length of a log line
	- Hyperlink and folder support in the worker terminal
	- Extra info about the job while/when they run
	- Changelog to plugin repository
	- Tooltip to better explain the plugin manager actions
	- Actions to refresh custom locks
	- Plugin actions can now use toast to notify the user if needed
	- Single-Instance System Lock, now you can run only on instance of the app at a time (opt-out available)
Changes:
	- The progress report now is formatted in a way that avoid spamming multiple times the same log progress
	- Capabilities runner now have logger terminal
Fixed:
	- Plugin got stuck on unloading if something failed during a procedure
	- Plugins locks would not update in the flow editor until a restart
	- Plugins downloaded from remote could fail due to java heap space, now they're written to the disk as they're downloaded
	- Panning in the flow editor would automatically save the flow
	- Holding ctrl to edit a node connection would fail to connect to a different node/port
	- Autoscroll in terminal would fail under heavy load
	- ReadOnly flows should now be properly locked to prevent changes
	- Node readyness state now account for the lockstate of the selected node parameters (at creation time)
	- Changes in the plugin states should now properly reflect live in the flow editor/manager
	- Reinstalling plugins with the same version should nwo properly update all the new/old capabilities without need for a restart
	- System node regexes are now correctly executed and validated by the flow runner
	- Not required nodes are now optional in the flor runner
	- Properly cleaned old plugin jars when removing/updating plugins
----------------------------------------------------------------------------------------------------
Version: 2.0.1
Date: 24-08-2026
Changes:
	- Minor changes on how big plugin loading is handled/siplayed to the user
----------------------------------------------------------------------------------------------------
Version: 2.0.0
VersionName: Portable Chihuahua
Date: 21-08-2026
Changes:
  - The cancel button in job operation is now disabled in non-cancelable phases
  - JobManager sandbox cleanup now has retry to cancel sandbox up to 3 times with a notification if errors occur
  - Isolated all third-party plugin lifecycle operations
  - Ensured long-running loops jobs react immediately to coroutine cancellation
  - IO operations in flows now follow Exponential Backoff logic instead of fixed retry timing
  - Callers update state instantly in memory and use a version-tracked ioMutex for disk persistence
  - Support for parallel state transitions for distinct plugins
  - Strengthened path traversal checks
  - Extended future backwards compatibility with plugins in some cases
  - Minor GUI optimizations and changes
  - Dynamic locks to expand on how a plugin unlocks its features 
  - Plugin Capabilities are now scrollable and searchable
  - Enforced minAppVersion on local installations too
Added:
  - Whitelist/Blacklist folder for plugin access with additional Unrestricted mode
  - New mechanism and dialogs for managing jar signatures
  - 6 previously invisible settings: animationsEnabled, compressedLogsToKeep, showInfo, showWarning, showError, strictSignatureChecking, fileAccessMode, checkOnStartup
  - Support for portable installations with self-contained data directory, cache management options, and host-isolation
  - Local repositories
  - Custom locks for enums/capabilities
  - Parameters to plugin actions
  - PluginStorage to give plugins a way to have custom persistent data
  - PluginSetting navigation when pressing on locked components
  - Changelog now supports named updates
Fixed:
  - Locks are now safely evicted from jarLocks when no active operations remain
  - Fixed an issue where switches required a manual toggle to activate from their default state
Planned:
  - ~~A button to clear the sandbox folder~~ (2.1.0)
  - CLI version of the application, right now only an experimental cli
Note:
  - Since PluginLoader operates synchronously on URLClassLoader and Java reflection (which are JVM-specific), standard JVM synchronization works. Replacing synchronized with Kotlin's @Synchronized or kotlinx.coroutines.sync.Mutex is cleaner for KMP but it's not a priority.
----------------------------------------------------------------------------------------------------
Version: 1.7.3
Date: 16-07-2026
Changes:
	- The splash screen is now way faster
	- Switched to a temporary new dropdown menu for style
	- System nodes correctly have path/file path/folder 
	- SemanticTypes with only the base will accept any SemanticType with that base (e.g. path will accept path/file)
	- The search bar now filters system nodes too
	- Now to move around in the flow editor use right-click, to select multiple nodes use left-click 
	- Auto Scroll is now toggleable in execution
Added:
	- When hovering a node connection, the related noted to that connection will be highlighted, and the others dimmed
	- Copying and pasting nodes and group of nodes
	- A toast when a plugin fails to install to let the user know the reason
	- option to make system node input optional
	- option to add default to the system input node
	- Padding while holding a connection in the flow editor
	- Flow version and description editor fields
	- Export flow to string (basically gzip+base64) to copy paste flows more easily in chat
	- Pressing on a flow navigate to the flow runner to that specific flow 
  - Pressing on a plugin navigates to the capability runner for that plugin (when possible)
  - Middle click (hold) to pan inside the flow editor
  - Individual progress bar in flows
  - Resizeable flow logs
  - Customizable flow logs history size
  - Log export to jobs
  - OutputData is now selectable 
  - Custom titlebar
Fixed:
	- Output path field would appear required even though it would be autogenerated/not needed
	- The color field had 2 buttons for opening a color picker, but only one worked, removed the broken one
	- When deleting a flow installed from remote it became impossible to open the flow tab of a repo
  - Sometimes flows were parsed incorrectly when downloaded from remote
  - Configuration changes of plugin would require a plugin reload
----------------------------------------------------------------------------------------------------
Version: 1.7.2
Date: 13-07-2026
Fixed:
	- Minor plugin api compilation problem regarding incorrect optional plugin setting parsing and tagging
----------------------------------------------------------------------------------------------------
Version: 1.7.1
Date: 13-07-2026
Added:
	- Plugin-api version to the compiled plugin version
Changes:
  - New and improved plugin settings
  - Now the required plugin setting for specific capabilities will not prevent the plugin from working, only the capabilities locked behind them
  - Plugin capabilities with obligatory parameters are now not shown as required in plugin settings
  - Node fields are now the same as capability fields
  - Now incompatible plugin by version (installed or not) should be properly displayed as such
  - Plugins are now encouraged to define a list of compatible operating systems
----------------------------------------------------------------------------------------------------
Version: 1.7.0
Date: 01-07-2026
Added:
	- It's not possible to change a connection destination/origin after its creation
	- Tooltip names for the capability/flows with long names
	- Flows and Nodes now are in a not-ready state if a required parameter is not connected or has a default
	- Components no longer default to the color purple for accents
	- PluginsSetting can now define constraints like the CapabilityParameter
	- Signing for manifest files
	- Splash screen when opening the application
	- A couple of nodes to move content out of the sandbox
Changes:
  - now updating a plugin will make the button reflect what's happening to avoid confusion
  - shift is not used to fast delete a node connection
  - BIG refactor to the plugin-api so 1.7.x is not compatible with 1.6.x
  - PluginFileSystem is completely revamped with new features and pipelines to follow to be compliant with best practices for plugins
  - Update download are more resilient
Fixed:
  - Broken flow would appear as running
  - plugin-api would improperly identify the required capability param
----------------------------------------------------------------------------------------------------
Version: 1.6.1
Date: 13-06-2026
Changes:
	- Minor improvements to the codebase
Fixed:
  - Parsing of null / empty values in flows
  - Create folder system node not accepting connection in the path port
Planned:
  - ~~Create folder would return an error if the folder already existed~~ (fixed)
----------------------------------------------------------------------------------------------------
Version: 1.6.0
Date: 12-06-2026
Changes:
	- Updated dependencies
	- Execute -> Flows / Capabilities
	- Flow editor is now only accessible by the flow manager
	- Changelog markdown strikethrough updated do double \~\~ from single
	- Various minor internal improvements
Removed:
	- Dedicated sections for flows and plugins
Added:
	- Better logging for plugin loading step 
	- Dedicated section for repository and manager
	- System node to create a new folder with a specific name given a directory
	- Dynamic node Parameters, list and similar now allow for multiple connections in the port
	- Capabilities locked behind required plugin setting/s
	- Capabilities only available in flows 
	- Capabilities only available in standard execution 
	- Autosave setting for flows
	- Dense CapabilityOutput
	- Nodes are not compactable in input/output to accomodate nodes with lots of input/outputs
	- Migration logic for plugins who change capabilities (update flows where possible)
	- Tooltip for node ports
Fixed:
	- Moving multiple selected nodes would not animate all the connection properly until movement stopped
	- Capabilities with lots of input/output would not be drawn correctly
	- When a capability used by a flow is changed, the flow is marked as broken if not updatable / alternative available
	- When a flow is installed the install button would not change to installed until reentering the tab/page
	- Parsing of list elements in flows runner
----------------------------------------------------------------------------------------------------
Version: 1.5.2
Date: 23-05-2026
Fixed:
  - JOB executor not closing some job correctly
  - Release date of version 1.5.1 in changelog
----------------------------------------------------------------------------------------------------
Version: 1.5.1
Date: 23-05-2026
Added:
	- Iterator node
	- Comparator node
	- Converter can now convert Int to Bool (try)
	- Ability to search/type path/folder and them be resolved by the application when working with flows and capabilities
	- Common semantic type analysis with custom input fields based on those
	- Optional regex support to validate string input
Changes:
	- Restyled the ui a bit more
	- System dialogs are now blocking for the ui
	- Moved managed folders to the settings
----------------------------------------------------------------------------------------------------
Version: 1.5.0
Date: 20-05-2026
Changes:
	- Major ui rework
Fixed:
	- Updater on windows now launches with correct path when applicable (.jar is not updatable)
  - The update page now correctly displays the change description
  - Quick links now works
Added:
  - Plugin can now define which os they support (linux, windows, macos)
  - Plugin can now define multiple return values
  - Plugin can now add custom types (mime/type) to the return values
  - Check to ensure the plugin is compatible with the app version
  - Plugin signature
  - Library used in the about section
----------------------------------------------------------------------------------------------------
Version: 1.4.1
Date: 12-05-2026
Added
	- Ended jobs tab to see the logs and what happened 
Changes:
  - Incremented time to download the update before closing the connection (cut if not data has been transferred in 30s)
  - Implemented new system for the settings generation and control
Fixed:
  - Updater on windows not launching correctly (again)
  - Plugin-api failed to generate proper plugin if not settings were defined
Planned:
  - ~~The update page now correctly displays the change description~~
----------------------------------------------------------------------------------------------------
Version: 1.4.0
Date: 12-05-2026
Added:
  - Support for required and secret settings.
  - Button to directly open latest log
Changes:
  - Invalidating and unloading plugins on validation fail
  - Major refactor
Fixed:
  - Installing puling would be stuck on "required setup" whgen updating from local in some cases
----------------------------------------------------------------------------------------------------
Version: 1.3.3
Date: 10-05-2026
Fixed:
	- Updater on windows not launching correctly
	- App icon in the exe
	- After n_worker canceled jobs the application would be unable to start other jobs
  - Validation step would be run before installation
----------------------------------------------------------------------------------------------------
Version: 1.3.2
Date: 10-05-2026
Changes:
  - Install from remote ui is less of a mess
  - ChangelogParser is a bit more lenient with the separators, now anything longer than 50 "-" will count
Fixed:
  - Adding repo would fail due to hidden characters
  - Improper changelog divider
  - Repositories are correctly refreshed are start
----------------------------------------------------------------------------------------------------
Version: 1.3.1
Date: 09-05-2026
Added:
	- Checking for active jobs before updating
	- Update file is preserver to avoid downloading it every time
	- Updater now knows the correct installation path on windows
	- Added search popup for installing plugins from remote
Changes:
	- Remove custom downloading update popup
Fixed:
	- Application no longer checks for update every time it's opened when closed to tray
	- Application update progress bar correctly reports progress
	- Updates are now installed correctly (at least on windows)
----------------------------------------------------------------------------------------------------
Version: 1.3.0
Date: 08-05-2026
Added:
  - App logo by [Muh_zakaria](https://www.svgrepo.com/author/muh_zakaria/)
  - Changelog for 1.2.0
  - Manifest Preloading for Repositories
  - Support for **bold**, _italic_, ~strikethrough~, `monospace`, [links](https://www.google.com) in changelog
  - Plugin-Api PluginLoad endpoint executed after setup before validation
  - Plugin-Api required action feedback loop
Changes:
  - Unified changelog parser
  - Migrates plugin-api from java-library to KPM
Removed:
  - changelog in .txt format
Fixes:
  - release.yml no longer add all the tmp files to the release
Planned:
  - switch to proGuard (release distribution) for actual releases, for now it removes too much from the jar to make this viable
----------------------------------------------------------------------------------------------------
Version: 1.2.0
Date: 06-05-2026
Changes:
  - Split ExecutionContext into a PluginContext interface with focused sub-interfaces (PluginLogger, PluginFileSystem, PluginSignalManager, ...).
  - Introduced a sealed class ExecutionResult to replace the exception-based pausing mechanism.
  - Upgraded the KSP processor to generate an action registry and update the host to use PluginAction objects.
  - Decomposing pluginManager into four focused components: PluginRegistry, PluginInstaller, PluginLifecycleManager, and PluginScanner.
  - Ensuring atomicity in the PluginRegistry using a Mutex to protect state updates and persistence.
  - Trying to prevent memory leaks by strengthening the ownership contract in PluginLifecycleManager and ensuring PluginLoader reliably closes classloaders and nullifies references.
  - Decoupling from JobManager how plugin validation and setup jobs are handled.
  - Refactored ManifestProcessor, ManifestJsonGenerator, and KotlinGenerator to replace shortName with qualifiedName.
  - Completely removed ExecutionContext
  - Settings updates are now atomic and thread-safe.
  - Debounced persistence ensures minimal disk overhead.
  - Automated persistence to remove the risk of "forgotten save calls."
----------------------------------------------------------------------------------------------------
Version: 1.1.0
Date: 06-05-2026
Added:
  - Plugin Setting
  - Plugin Actions
  - Error checking while loading plugins
----------------------------------------------------------------------------------------------------
Version: 1.0.0
Date: 05-05-2026
Added:
  - Initial project setup
  - Added unified versioning with BuildKonfig
  - Integrated GitHub Actions for automatic releases
  - Implemented About section with Changelog viewer
  - Prepared unit testing environment with Kotest and MockK
----------------------------------------------------------------------------------------------------
Version: 0.1.0
Date: 01-05-2026
Added:
  - Conceptual prototype
