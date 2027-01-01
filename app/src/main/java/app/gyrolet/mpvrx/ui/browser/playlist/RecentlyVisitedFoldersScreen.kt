/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.ui.browser.playlist

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.gyrolet.mpvrx.R
import app.gyrolet.mpvrx.domain.recentlyplayed.repository.RecentlyPlayedRepository
import app.gyrolet.mpvrx.repository.NetworkRepository
import app.gyrolet.mpvrx.presentation.components.pullrefresh.PullRefreshBox
import app.gyrolet.mpvrx.ui.browser.LocalNavigationBarHeight
import app.gyrolet.mpvrx.ui.browser.cards.SourceChip
import app.gyrolet.mpvrx.ui.browser.cards.sourceChipColor
import app.gyrolet.mpvrx.ui.browser.components.BrowserTopBar
import app.gyrolet.mpvrx.ui.browser.networkstreaming.NetworkBrowserScreen
import app.gyrolet.mpvrx.ui.browser.states.EmptyState
import app.gyrolet.mpvrx.ui.browser.videolist.VideoListScreen
import app.gyrolet.mpvrx.ui.icons.Icon
import app.gyrolet.mpvrx.ui.icons.Icons
import app.gyrolet.mpvrx.ui.theme.wallpaperAwareBackgroundColor
import app.gyrolet.mpvrx.ui.utils.BottomOverlayAwareScreen
import app.gyrolet.mpvrx.ui.utils.LocalBackStack
import app.gyrolet.mpvrx.ui.utils.navigateTo
import app.gyrolet.mpvrx.ui.utils.popSafely
import app.gyrolet.mpvrx.utils.logging.Log
import app.gyrolet.mpvrx.utils.media.MediaUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class RecentlyVisitedFoldersViewModel(
  application: Application,
) : AndroidViewModel(application),
  KoinComponent {
  private val recentlyPlayedRepository: RecentlyPlayedRepository by inject()
  private val networkRepository: NetworkRepository by inject()

  private val _folders = MutableStateFlow<List<RecentlyVisitedFolder>>(emptyList())
  val folders: StateFlow<List<RecentlyVisitedFolder>> = _folders.asStateFlow()

  private val _isLoading = MutableStateFlow(true)
  val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

  private val refreshRevision = MutableStateFlow(0L)
  private val completedRefreshRevision = MutableStateFlow(0L)

  init {
    viewModelScope.launch {
      combine(
        recentlyPlayedRepository.observeRecentlyPlayed(limit = HISTORY_LIMIT),
        refreshRevision,
      ) { entities, revision ->
        entities to revision
      }.collect { (entities, revision) ->
        try {
          val resolved =
            withContext(Dispatchers.IO) {
              val connections = networkRepository.getAllConnectionsIncludingDeleted()
              RecentlyVisitedFolderResolver.resolveFolders(entities, connections)
            }
          _folders.value = resolved
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (e: Exception) {
          Log.e(TAG, "Error loading recently visited folders", e)
          _folders.value = emptyList()
        } finally {
          _isLoading.value = false
          completedRefreshRevision.value = revision
        }
      }
    }
  }

  suspend fun refresh() {
    val revision = refreshRevision.updateAndGet { it + 1L }
    completedRefreshRevision.first { it >= revision }
  }

  companion object {
    private const val TAG = "RecentlyVisitedFoldersVM"
    const val HISTORY_LIMIT = 200

    fun factory(application: Application) =
      object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
          RecentlyVisitedFoldersViewModel(application) as T
      }
  }
}

@Serializable
object RecentlyVisitedFoldersScreen : BottomOverlayAwareScreen {
  @OptIn(ExperimentalMaterial3Api::class)
  @Composable
  override fun Content() {
    val context = LocalContext.current
    val backStack = LocalBackStack.current
    val viewModel: RecentlyVisitedFoldersViewModel =
      viewModel(
        factory =
          RecentlyVisitedFoldersViewModel.factory(
            context.applicationContext as Application,
          ),
      )

    val folders by viewModel.folders.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val listState = remember { LazyListState() }
    val isRefreshing = remember { mutableStateOf(false) }
    val bottomClearance = LocalNavigationBarHeight.current

    Scaffold(
      containerColor = wallpaperAwareBackgroundColor(),
      topBar = {
        BrowserTopBar(
          title = stringResource(R.string.playlist_recently_visited),
          isInSelectionMode = false,
          selectedCount = 0,
          totalCount = folders.size,
          onBackClick = { backStack.popSafely() },
          onCancelSelection = {},
          onSettingsClick = {
            backStack.navigateTo(app.gyrolet.mpvrx.ui.preferences.PreferencesScreen)
          },
        )
      },
    ) { paddingValues ->
      Box(
        modifier =
          Modifier
            .fillMaxSize()
            .padding(paddingValues),
      ) {
        when {
          isLoading && folders.isEmpty() -> {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
              CircularProgressIndicator()
            }
          }

          folders.isEmpty() -> {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
              EmptyState(
                icon = Icons.RoundedFilled.History,
                title = stringResource(R.string.playlist_recently_visited_empty_title),
                message = stringResource(R.string.playlist_recently_visited_empty_message),
              )
            }
          }

          else -> {
            PullRefreshBox(
              isRefreshing = isRefreshing,
              onRefresh = { viewModel.refresh() },
              listState = listState,
              modifier = Modifier.fillMaxSize(),
            ) {
              LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding =
                  PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 8.dp,
                    bottom = bottomClearance + 16.dp,
                  ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                items(folders, key = RecentlyVisitedFolder::key) { folder ->
                  RecentlyVisitedFolderRow(
                    folder = folder,
                    onClick = {
                      when (val target = folder.target) {
                        is RecentlyVisitedFolderTarget.LocalFolder -> {
                          backStack.navigateTo(
                            VideoListScreen(
                              bucketId = target.path,
                              folderName = target.name,
                            ),
                          )
                        }

                        is RecentlyVisitedFolderTarget.NetworkFolder -> {
                          backStack.navigateTo(
                            NetworkBrowserScreen(
                              connectionId = target.connectionId,
                              connectionName = target.connectionName,
                              currentPath = target.path,
                              currentFolderName = target.name,
                            ),
                          )
                        }

                        is RecentlyVisitedFolderTarget.DirectNetworkFolder -> {
                          MediaUtils.playFile(
                            source = target.sampleVideoUrl,
                            context = context,
                            launchSource = "recently_played",
                            title = target.sampleVideoTitle,
                          )
                        }
                      }
                    },
                  )
                }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun RecentlyVisitedFolderRow(
  folder: RecentlyVisitedFolder,
  onClick: () -> Unit,
) {
  val localSourceLabel = stringResource(R.string.playlist_source_local)
  val sourceLabel =
    folder.protocol?.displayName
      ?: folder.protocolLabel
      ?: localSourceLabel
  val chipColor = sourceChipColor(folder.protocol, isNetwork = folder.isNetwork)

  Card(
    modifier =
      Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(16.dp))
        .clickable(onClick = onClick),
    shape = RoundedCornerShape(16.dp),
    colors =
      CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
      ),
  ) {
    Row(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 14.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Box(
        modifier =
          Modifier
            .size(48.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
              if (folder.isNetwork) {
                MaterialTheme.colorScheme.tertiaryContainer
              } else {
                MaterialTheme.colorScheme.secondaryContainer
              },
            ),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = Icons.RoundedFilled.Folder,
          contentDescription = null,
          modifier = Modifier.size(26.dp),
          tint =
            if (folder.isNetwork) {
              MaterialTheme.colorScheme.onTertiaryContainer
            } else {
              MaterialTheme.colorScheme.onSecondaryContainer
            },
        )
      }

      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Text(
          text = folder.name,
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = folder.subtitle,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          SourceChip(
            label = sourceLabel,
            color = chipColor,
          )
          Text(
            text = stringResource(R.string.playlist_recently_visited_video_count, folder.videoCount),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }

      Icon(
        imageVector = Icons.RoundedFilled.ChevronRight,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}
