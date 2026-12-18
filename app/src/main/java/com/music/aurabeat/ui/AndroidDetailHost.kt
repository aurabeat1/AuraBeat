package com.music.aurabeat.ui

import androidx.compose.ui.graphics.vector.ImageVector
import coil3.request.ImageRequest
import coil3.request.transformations
import com.music.aurabeat.data.LocalGroups
import com.music.aurabeat.data.canvas.AppleArtistArt
import com.music.aurabeat.data.canvas.AppleArtistArtRepository
import com.music.aurabeat.data.canvas.ArtistSignature
import com.music.aurabeat.data.canvas.ArtistSignatureRepository
import com.music.aurabeat.data.canvas.CanvasArtwork
import com.music.aurabeat.data.canvas.CanvasRepository
import com.music.aurabeat.data.canvas.SignatureInkTransformation
import com.music.aurabeat.ui.screens.deviceFolderIcon
import com.music.aurabeat.ui.screens.DetailHost
import kotlinx.coroutines.flow.StateFlow

object AndroidDetailHost : DetailHost {
    override fun cachedArt(name: String): AppleArtistArt? = AppleArtistArtRepository.cached(name)
    override suspend fun artFor(name: String, songTitles: List<String>?): AppleArtistArt? =
        AppleArtistArtRepository.artFor(name, songTitles)
    override val signatureUpdates: StateFlow<Int> get() = ArtistSignatureRepository.updates
    override fun signatureBase(enabled: Boolean, url: String) = ArtistSignatureRepository.effectiveBaseUrl(enabled, url)
    override fun cachedSignature(name: String, base: String?): ArtistSignature? = ArtistSignatureRepository.cached(name, base)
    override suspend fun signatureFor(name: String, base: String?): ArtistSignature? = ArtistSignatureRepository.signatureFor(name, base)
    override fun ImageRequest.Builder.signatureInk() { transformations(SignatureInkTransformation) }
    override suspend fun canvasForAlbum(album: String, artist: String): CanvasArtwork? = CanvasRepository.canvasForAlbum(album, artist)
    override fun isLocalArtist(browseId: String) = LocalGroups.isArtist(browseId)
    override fun folderIcon(browseId: String): ImageVector? = deviceFolderIcon(browseId)
}

