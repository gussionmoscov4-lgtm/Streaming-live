package com.stream.prime.overlay

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.stream.prime.settings.SettingsManager
import kotlin.math.abs

/**
 * Named overlay compositions with independent Horizontal (16:9) and Vertical (9:16) slots.
 * The active project for the current streaming mode is mirrored into OverlayManager for live rendering.
 */
object OverlayProjectManager {
  private const val PREFS = "overlay_projects"
  private const val KEY_PROJECTS = "projects_json"
  private const val KEY_ACTIVE = "active_project_id"
  private const val KEY_ACTIVE_HORIZONTAL = "active_horizontal_project_id"
  private const val KEY_ACTIVE_VERTICAL = "active_vertical_project_id"
  private const val KEY_DEFAULT_LAYOUT_VERSION = "default_layout_version"
  private const val DEFAULT_LAYOUT_VERSION = 3
  private val gson = Gson()

  fun currentStreamingOrientation(context: Context): OverlayOrientation {
    return if (SettingsManager.getStreamingMode(context) == "Vertical") {
      OverlayOrientation.VERTICAL
    } else {
      OverlayOrientation.HORIZONTAL
    }
  }

  fun load(context: Context): List<OverlayProject> {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val json = prefs.getString(KEY_PROJECTS, null)
    if (!json.isNullOrBlank()) {
      runCatching {
        val type = object : TypeToken<List<OverlayProject>>() {}.type
        val storedProjects: List<OverlayProject> = gson.fromJson(json, type)
        if (storedProjects.isNotEmpty()) {
          val needsDefaultRepair = prefs.getInt(KEY_DEFAULT_LAYOUT_VERSION, 0) < DEFAULT_LAYOUT_VERSION
          val normalizedOrientation = storedProjects.map { project ->
            if (project.orientation == null) {
              val inferred = if (project.config.screenPreset == ScreenPreset.PORTRAIT &&
                SettingsManager.getStreamingMode(context) == "Vertical"
              ) {
                OverlayOrientation.VERTICAL
              } else {
                OverlayOrientation.HORIZONTAL
              }
              project.copy(orientation = inferred)
            } else {
              project
            }
          }
          val repairedProjects = if (needsDefaultRepair) {
            repairRestoredBlankDefaultProject(context, normalizedOrientation)
          } else {
            normalizedOrientation
          }
          val projects = alignDefaultLayoutsToCurrentCanvas(context, repairedProjects)
          val storedHorizontalId = prefs.getString(KEY_ACTIVE_HORIZONTAL, null)
          val storedVerticalId = prefs.getString(KEY_ACTIVE_VERTICAL, null)
          val storedActiveId = prefs.getString(KEY_ACTIVE, null)
          val reconciled = reconcilePerOrientation(
            projects,
            preferredHorizontalId = storedHorizontalId ?: storedActiveId,
            preferredVerticalId = storedVerticalId ?: storedActiveId
          )
          if (
            needsDefaultRepair ||
            reconciled.projects != storedProjects ||
            reconciled.activeHorizontalId != storedHorizontalId ||
            reconciled.activeVerticalId != storedVerticalId
          ) {
            saveAll(
              context,
              reconciled.projects,
              reconciled.activeHorizontalId,
              reconciled.activeVerticalId
            )
            mirrorCurrentOrientationToOverlayManager(context, reconciled.projects, reconciled.activeHorizontalId, reconciled.activeVerticalId)
          }
          return reconciled.projects
        }
      }
    }
    val current = OverlayManager.load(context)
    val initialOrientation = currentStreamingOrientation(context)
    val migrated = OverlayProject(
      id = newId(),
      name = "My Overlay",
      config = if (current.layers.isEmpty()) defaultConfig(context, initialOrientation, current) else current,
      orientation = initialOrientation
    )
    saveAll(
      context,
      listOf(migrated),
      activeHorizontalId = if (initialOrientation == OverlayOrientation.HORIZONTAL) migrated.id else null,
      activeVerticalId = if (initialOrientation == OverlayOrientation.VERTICAL) migrated.id else null
    )
    return listOf(migrated)
  }

  fun activeIdForOrientation(context: Context, orientation: OverlayOrientation): String? {
    val projects = load(context)
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val key = if (orientation == OverlayOrientation.VERTICAL) KEY_ACTIVE_VERTICAL else KEY_ACTIVE_HORIZONTAL
    val storedId = prefs.getString(key, null)
    val matching = projects.filter { it.resolvedOrientation() == orientation }
    if (matching.isEmpty()) return null
    return storedId?.takeIf { id -> matching.any { it.id == id } }
      ?: matching.firstOrNull { it.config.enabled }?.id
      ?: matching.first().id
  }

  fun activeId(context: Context): String {
    val projects = load(context)
    val currentOrientation = currentStreamingOrientation(context)
    return activeIdForOrientation(context, currentOrientation)
      ?: context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ACTIVE, null)
        ?.takeIf { id -> projects.any { it.id == id } }
      ?: projects.first().id
  }

  fun get(context: Context, id: String): OverlayProject? = load(context).firstOrNull { it.id == id }

  fun create(
    context: Context,
    name: String? = null,
    orientation: OverlayOrientation = currentStreamingOrientation(context)
  ): OverlayProject {
    val existing = load(context)
    val defaultPrefix = if (orientation == OverlayOrientation.VERTICAL) "Vertical Overlay" else "Horizontal Overlay"
    val projectName = name?.takeIf { it.isNotBlank() } ?: "$defaultPrefix ${existing.count { it.resolvedOrientation() == orientation } + 1}"
    val project = OverlayProject(
      id = newId(),
      name = projectName,
      config = defaultConfig(context, orientation),
      orientation = orientation
    )
    val projects = existing + project
    saveAll(
      context,
      projects,
      activeIdForOrientation(context, OverlayOrientation.HORIZONTAL),
      activeIdForOrientation(context, OverlayOrientation.VERTICAL)
    )
    return project
  }

  fun save(context: Context, project: OverlayProject) {
    val projects = load(context).toMutableList()
    val updated = project.copy(
      orientation = project.resolvedOrientation(),
      updatedAt = System.currentTimeMillis()
    )
    val index = projects.indexOfFirst { it.id == project.id }
    if (index >= 0) projects[index] = updated else projects.add(updated)

    var activeHorizontal = activeIdForOrientation(context, OverlayOrientation.HORIZONTAL)
    var activeVertical = activeIdForOrientation(context, OverlayOrientation.VERTICAL)
    val orientation = updated.resolvedOrientation()

    val finalProjects = if (updated.config.enabled) {
      val selection = enableOnlyForOrientation(projects, updated.id, orientation)
      if (orientation == OverlayOrientation.VERTICAL) {
        activeVertical = updated.id
      } else {
        activeHorizontal = updated.id
      }
      selection
    } else {
      projects
    }

    saveAll(context, finalProjects, activeHorizontal, activeVertical)
    mirrorCurrentOrientationToOverlayManager(context, finalProjects, activeHorizontal, activeVertical)
  }

  fun activate(context: Context, id: String) {
    setEnabled(context, id, true)
  }

  /**
   * Enabling a project makes it live for its orientation (Horizontal or Vertical)
   * and atomically disables other projects of the SAME orientation, without affecting
   * the active overlay of the opposite orientation.
   */
  fun setEnabled(context: Context, id: String, enabled: Boolean) {
    val projects = load(context)
    val target = projects.firstOrNull { it.id == id } ?: return
    val targetOrientation = target.resolvedOrientation()
    val now = System.currentTimeMillis()

    var activeHorizontal = activeIdForOrientation(context, OverlayOrientation.HORIZONTAL)
    var activeVertical = activeIdForOrientation(context, OverlayOrientation.VERTICAL)

    val updatedProjects = if (enabled) {
      if (targetOrientation == OverlayOrientation.VERTICAL) {
        activeVertical = id
      } else {
        activeHorizontal = id
      }
      enableOnlyForOrientation(
        projects.map { project ->
          if (project.id == id) {
            project.copy(config = project.config.copy(enabled = true), updatedAt = now)
          } else {
            project
          }
        },
        id,
        targetOrientation
      )
    } else {
      projects.map { project ->
        if (project.id == id) {
          project.copy(config = project.config.copy(enabled = false), updatedAt = now)
        } else {
          project
        }
      }
    }

    saveAll(context, updatedProjects, activeHorizontal, activeVertical)
    mirrorCurrentOrientationToOverlayManager(context, updatedProjects, activeHorizontal, activeVertical)
  }

  fun delete(context: Context, id: String) {
    val remaining = load(context).filterNot { it.id == id }.toMutableList()
    if (remaining.isEmpty()) {
      val orientation = currentStreamingOrientation(context)
      remaining += OverlayProject(
        id = newId(),
        name = "My Overlay",
        config = defaultConfig(context, orientation),
        orientation = orientation
      )
    }
    val activeHorizontal = activeIdForOrientation(context, OverlayOrientation.HORIZONTAL)
      ?.takeIf { hid -> remaining.any { it.id == hid && it.resolvedOrientation() == OverlayOrientation.HORIZONTAL } }
      ?: remaining.firstOrNull { it.resolvedOrientation() == OverlayOrientation.HORIZONTAL }?.id
    val activeVertical = activeIdForOrientation(context, OverlayOrientation.VERTICAL)
      ?.takeIf { vid -> remaining.any { it.id == vid && it.resolvedOrientation() == OverlayOrientation.VERTICAL } }
      ?: remaining.firstOrNull { it.resolvedOrientation() == OverlayOrientation.VERTICAL }?.id

    saveAll(context, remaining, activeHorizontal, activeVertical)
    mirrorCurrentOrientationToOverlayManager(context, remaining, activeHorizontal, activeVertical)
  }

  /**
   * Loads the active OverlayConfig matching the stream canvas orientation (Vertical for TikTok/9:16,
   * Horizontal for YouTube/16:9).
   */
  fun loadForOrientation(context: Context, isVertical: Boolean): OverlayConfig {
    val orientation = if (isVertical) OverlayOrientation.VERTICAL else OverlayOrientation.HORIZONTAL
    val projects = load(context)
    val matching = projects.filter { it.resolvedOrientation() == orientation }
    if (matching.isEmpty()) {
      return OverlayConfig(enabled = false)
    }
    val preferredId = activeIdForOrientation(context, orientation)
    val activeProject = matching.firstOrNull { it.id == preferredId && it.config.enabled }
      ?: matching.firstOrNull { it.config.enabled }
    return activeProject?.config ?: OverlayConfig(enabled = false)
  }

  /** Mirrors the active overlay for the current Streaming Mode into OverlayManager. */
  fun syncActiveOverlayToCurrentMode(context: Context) {
    val projects = load(context)
    val activeHorizontal = activeIdForOrientation(context, OverlayOrientation.HORIZONTAL)
    val activeVertical = activeIdForOrientation(context, OverlayOrientation.VERTICAL)
    mirrorCurrentOrientationToOverlayManager(context, projects, activeHorizontal, activeVertical)
  }

  private fun mirrorCurrentOrientationToOverlayManager(
    context: Context,
    projects: List<OverlayProject>,
    activeHorizontalId: String?,
    activeVerticalId: String?
  ) {
    val currentOrientation = currentStreamingOrientation(context)
    val preferredId = if (currentOrientation == OverlayOrientation.VERTICAL) activeVerticalId else activeHorizontalId
    val matching = projects.filter { it.resolvedOrientation() == currentOrientation }
    val live = matching.firstOrNull { it.id == preferredId }
      ?: matching.firstOrNull { it.config.enabled }
    if (live != null) {
      OverlayManager.save(context, live.config)
    } else {
      OverlayManager.save(context, OverlayConfig(enabled = false))
    }
  }

  private fun saveAll(
    context: Context,
    projects: List<OverlayProject>,
    activeHorizontalId: String?,
    activeVerticalId: String?
  ) {
    val currentOrientation = currentStreamingOrientation(context)
    val legacyActive = (if (currentOrientation == OverlayOrientation.VERTICAL) activeVerticalId else activeHorizontalId)
      ?: activeHorizontalId
      ?: activeVerticalId
      ?: projects.firstOrNull()?.id
      ?: ""
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
      .putString(KEY_PROJECTS, gson.toJson(projects))
      .putString(KEY_ACTIVE, legacyActive)
      .putString(KEY_ACTIVE_HORIZONTAL, activeHorizontalId)
      .putString(KEY_ACTIVE_VERTICAL, activeVerticalId)
      .putInt(KEY_DEFAULT_LAYOUT_VERSION, DEFAULT_LAYOUT_VERSION)
      .apply()
  }

  private fun defaultConfig(
    context: Context,
    orientation: OverlayOrientation,
    current: OverlayConfig = OverlayManager.load(context)
  ): OverlayConfig {
    val defaultPreset = if (orientation == OverlayOrientation.VERTICAL) {
      ScreenPreset.PORTRAIT
    } else {
      ScreenPreset.LANDSCAPE
    }
    return freshOverlayConfig(
      current,
      OverlayManager.defaultScreenLayoutForOrientation(
        context,
        orientation,
        ScreenPreset.PORTRAIT,
        current.portraitScreenFitMode
      ),
      OverlayManager.defaultScreenLayoutForOrientation(
        context,
        orientation,
        ScreenPreset.LANDSCAPE,
        current.landscapeScreenFitMode
      )
    ).copy(screenPreset = defaultPreset)
  }

  private fun repairRestoredBlankDefaultProject(
    context: Context,
    projects: List<OverlayProject>
  ): List<OverlayProject> {
    val project = projects.singleOrNull() ?: return projects
    if (project.name != "My Overlay" || project.config.layers.isNotEmpty()) return projects
    val orientation = project.resolvedOrientation()
    return listOf(
      project.copy(
        config = resetScreenLayouts(
          project.config,
          OverlayManager.defaultScreenLayoutForOrientation(
            context,
            orientation,
            ScreenPreset.PORTRAIT,
            project.config.portraitScreenFitMode
          ),
          OverlayManager.defaultScreenLayoutForOrientation(
            context,
            orientation,
            ScreenPreset.LANDSCAPE,
            project.config.landscapeScreenFitMode
          )
        )
      )
    )
  }

  /**
   * Aligns untouched default layouts to each project's own orientation canvas aspect
   * (Horizontal 16:9 or Vertical 9:16), preserving custom user transforms.
   */
  private fun alignDefaultLayoutsToCurrentCanvas(
    context: Context,
    projects: List<OverlayProject>
  ): List<OverlayProject> {
    val verticalAspect = OverlayManager.canvasAspectForOrientation(context, OverlayOrientation.VERTICAL)
    val landscapeAspect = OverlayManager.canvasAspectForOrientation(context, OverlayOrientation.HORIZONTAL)
    val captureLandscapeAspect = CaptureDisplayAspect.landscapeAspect(context)

    return projects.map { project ->
      val config = project.config
      val targetAspect = if (project.resolvedOrientation() == OverlayOrientation.VERTICAL) {
        verticalAspect
      } else {
        landscapeAspect
      }
      val knownPortraitDefaults = listOf(verticalAspect, landscapeAspect).map { canvasAspect ->
        CaptureOrientation.defaultLayout(
          canvasAspect,
          ScreenPreset.PORTRAIT,
          config.portraitScreenFitMode,
          captureLandscapeAspect
        )
      }
      val knownLandscapeDefaults = listOf(verticalAspect, landscapeAspect).map { canvasAspect ->
        CaptureOrientation.defaultLayout(
          canvasAspect,
          ScreenPreset.LANDSCAPE,
          config.landscapeScreenFitMode,
          captureLandscapeAspect
        )
      }
      val alignedConfig = recenterLayoutsStillAtDefaults(
        current = config,
        knownPortraitDefaults = knownPortraitDefaults,
        knownLandscapeDefaults = knownLandscapeDefaults,
        targetPortraitDefault = CaptureOrientation.defaultLayout(
          targetAspect,
          ScreenPreset.PORTRAIT,
          config.portraitScreenFitMode,
          captureLandscapeAspect
        ),
        targetLandscapeDefault = CaptureOrientation.defaultLayout(
          targetAspect,
          ScreenPreset.LANDSCAPE,
          config.landscapeScreenFitMode,
          captureLandscapeAspect
        )
      )
      if (alignedConfig == config) project else project.copy(config = alignedConfig)
    }
  }

  private fun newId(): String = "overlay_${System.currentTimeMillis()}_${(100..999).random()}"
}

internal data class OrientationReconcileResult(
  val projects: List<OverlayProject>,
  val activeHorizontalId: String?,
  val activeVerticalId: String?
)

internal fun reconcilePerOrientation(
  projects: List<OverlayProject>,
  preferredHorizontalId: String?,
  preferredVerticalId: String?
): OrientationReconcileResult {
  var result = projects
  val horizontalProjects = result.filter { it.resolvedOrientation() == OverlayOrientation.HORIZONTAL }
  val verticalProjects = result.filter { it.resolvedOrientation() == OverlayOrientation.VERTICAL }

  val hWinner = selectOrientationWinner(horizontalProjects, preferredHorizontalId)
  if (hWinner != null) {
    result = enableOnlyForOrientation(result, hWinner.id, OverlayOrientation.HORIZONTAL)
  }

  val vWinner = selectOrientationWinner(verticalProjects, preferredVerticalId)
  if (vWinner != null) {
    result = enableOnlyForOrientation(result, vWinner.id, OverlayOrientation.VERTICAL)
  }

  val activeHorizontalId = hWinner?.id
    ?: preferredHorizontalId?.takeIf { id -> horizontalProjects.any { it.id == id } }
    ?: horizontalProjects.firstOrNull()?.id
  val activeVerticalId = vWinner?.id
    ?: preferredVerticalId?.takeIf { id -> verticalProjects.any { it.id == id } }
    ?: verticalProjects.firstOrNull()?.id

  return OrientationReconcileResult(result, activeHorizontalId, activeVerticalId)
}

private fun selectOrientationWinner(
  orientationProjects: List<OverlayProject>,
  preferredId: String?
): OverlayProject? {
  val enabled = orientationProjects.filter { it.config.enabled }
  if (enabled.isEmpty()) return null
  return enabled.firstOrNull { it.id == preferredId } ?: enabled.maxBy { it.updatedAt }
}

internal fun enableOnlyForOrientation(
  projects: List<OverlayProject>,
  enabledId: String,
  orientation: OverlayOrientation
): List<OverlayProject> {
  return projects.map { project ->
    if (project.resolvedOrientation() != orientation) {
      project
    } else {
      val shouldEnable = project.id == enabledId
      if (project.config.enabled == shouldEnable) project
      else project.copy(config = project.config.copy(enabled = shouldEnable))
    }
  }
}

internal fun freshOverlayConfig(
  current: OverlayConfig,
  portraitResetLayout: ScreenLayout,
  landscapeResetLayout: ScreenLayout
): OverlayConfig = resetScreenLayouts(
  current,
  portraitResetLayout,
  landscapeResetLayout
).copy(
  enabled = false,
  layers = emptyList(),
  portraitScreenLocked = false,
  landscapeScreenLocked = false,
  screenLayerPosition = 0
)

internal fun resetScreenLayouts(
  current: OverlayConfig,
  portraitResetLayout: ScreenLayout,
  landscapeResetLayout: ScreenLayout
): OverlayConfig = current.copy(
  screenLayout = portraitResetLayout,
  landscapeScreenLayout = landscapeResetLayout
)

internal fun recenterLayoutsStillAtDefaults(
  current: OverlayConfig,
  knownPortraitDefaults: List<ScreenLayout>,
  knownLandscapeDefaults: List<ScreenLayout>,
  targetPortraitDefault: ScreenLayout,
  targetLandscapeDefault: ScreenLayout
): OverlayConfig = current.copy(
  screenLayout = if (knownPortraitDefaults.any { current.screenLayout.nearlyEquals(it) }) {
    targetPortraitDefault
  } else {
    current.screenLayout
  },
  landscapeScreenLayout = if (knownLandscapeDefaults.any {
      current.landscapeScreenLayout.nearlyEquals(it)
    }) {
    targetLandscapeDefault
  } else {
    current.landscapeScreenLayout
  }
)

private fun ScreenLayout.nearlyEquals(other: ScreenLayout, tolerance: Float = 0.05f): Boolean =
  abs(positionXPct - other.positionXPct) <= tolerance &&
    abs(positionYPct - other.positionYPct) <= tolerance &&
    abs(scalePct - other.scalePct) <= tolerance &&
    abs(rotationDegrees - other.rotationDegrees) <= tolerance

internal data class OverlayProjectSelection(
  val projects: List<OverlayProject>,
  val activeId: String
)

/** Legacy single-slot reconciliation kept for unit-test compatibility. */
internal fun reconcileSelection(
  projects: List<OverlayProject>,
  preferredActiveId: String?
): OverlayProjectSelection {
  require(projects.isNotEmpty())
  val validPreferredId = preferredActiveId?.takeIf { id -> projects.any { it.id == id } }
  val enabledProjects = projects.filter { it.config.enabled }
  if (enabledProjects.isEmpty()) {
    return OverlayProjectSelection(projects, validPreferredId ?: projects.first().id)
  }
  val winner = enabledProjects.firstOrNull { it.id == validPreferredId }
    ?: enabledProjects.maxBy { it.updatedAt }
  return enableOnly(projects, winner.id)
}

internal fun enableOnly(projects: List<OverlayProject>, enabledId: String): OverlayProjectSelection {
  require(projects.any { it.id == enabledId })
  return OverlayProjectSelection(
    projects = projects.map { project ->
      val shouldEnable = project.id == enabledId
      if (project.config.enabled == shouldEnable) project
      else project.copy(config = project.config.copy(enabled = shouldEnable))
    },
    activeId = enabledId
  )
}
