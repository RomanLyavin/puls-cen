package com.pulscen.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pulscen.app.ui.screens.AuthScreen
import com.pulscen.app.ui.screens.HomeScreen
import com.pulscen.app.ui.screens.ProductScreen
import com.pulscen.app.ui.screens.ProfileScreen
import com.pulscen.app.ui.screens.VerifyScreen

@Composable
fun AppRoot(vm: AppViewModel = viewModel()) {
    val restoring by vm.restoring.collectAsStateWithLifecycle()
    if (restoring) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator()
        }
        return
    }
    val screen by vm.screen.collectAsStateWithLifecycle()
    when (val current = screen) {
        Screen.Auth -> AuthScreen(vm)
        Screen.Verify -> VerifyScreen(vm)
        Screen.Home -> HomeScreen(vm)
        is Screen.ProductDetails -> ProductScreen(vm, current.id)
        Screen.Profile -> ProfileScreen(vm)
    }
}
