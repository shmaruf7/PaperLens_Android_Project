package com.paperlens.scanner.ui

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.paperlens.scanner.ui.assistant.AssistantScreen
import com.paperlens.scanner.ui.capture.BookCaptureScreen
import com.paperlens.scanner.ui.capture.IdCardCaptureScreen
import com.paperlens.scanner.ui.document.DocumentScreen
import com.paperlens.scanner.ui.document.OrganizeScreen
import com.paperlens.scanner.ui.editor.CropScreen
import com.paperlens.scanner.ui.editor.MarkupScreen
import com.paperlens.scanner.ui.editor.PageEditorScreen
import com.paperlens.scanner.ui.files.PdfEditScreen
import com.paperlens.scanner.ui.files.PdfPagesScreen
import com.paperlens.scanner.ui.files.ReaderScreen
import com.paperlens.scanner.ui.home.HomeScreen
import com.paperlens.scanner.ui.ocr.TextEditScreen
import com.paperlens.scanner.ui.settings.SettingsScreen

@Composable
fun AppNav(incoming: Uri? = null) {
    val nav = rememberNavController()
    var waiting by remember { mutableStateOf(incoming) }
    val pageArgs = listOf(
        navArgument("id") { type = NavType.StringType },
        navArgument("index") { type = NavType.IntType },
    )

    NavHost(navController = nav, startDestination = "home") {
        composable("home") {
            HomeScreen(
                onOpenDoc = { id -> nav.navigate("doc/$id?page=0") },
                onOpenSettings = { nav.navigate("settings") },
                incoming = waiting,
                onIncomingHandled = { waiting = null },
                onOpenFile = { id, start -> nav.navigate("read/$id?start=$start") },
                onCapture = { mode -> nav.navigate(if (mode == ScanMode.BOOK) "capture/book" else "capture/id") },
            )
        }
        composable("capture/id") {
            IdCardCaptureScreen(
                onBack = { nav.popBackStack() },
                onOpenDoc = { id -> nav.navigate("doc/$id?page=0") { popUpTo("home") } },
            )
        }
        composable("capture/book") {
            BookCaptureScreen(
                onBack = { nav.popBackStack() },
                onOpenDoc = { id -> nav.navigate("doc/$id?page=0") { popUpTo("home") } },
            )
        }
        composable(
            "doc/{id}?page={page}",
            arguments = listOf(
                navArgument("id") { type = NavType.StringType },
                navArgument("page") { type = NavType.IntType; defaultValue = 0 },
            ),
        ) { entry ->
            val id = entry.arguments?.getString("id") ?: return@composable
            val page = entry.arguments?.getInt("page") ?: 0
            DocumentScreen(
                docId = id,
                startPage = page,
                onBack = { nav.popBackStack() },
                onEditPage = { i -> nav.navigate("edit/$id/$i") },
                onCropPage = { i -> nav.navigate("crop/$id/$i") },
                onEditText = { i -> nav.navigate("text/$id/$i") },
                onOrganize = { nav.navigate("organize/$id") },
                onAssistant = { nav.navigate("assistant/$id") },
            )
        }
        composable("edit/{id}/{index}", arguments = pageArgs) { entry ->
            val id = entry.arguments?.getString("id") ?: return@composable
            val index = entry.arguments?.getInt("index") ?: 0
            PageEditorScreen(
                docId = id,
                index = index,
                onBack = { nav.popBackStack() },
                onCrop = { nav.navigate("crop/$id/$index") },
                onMarkup = { nav.navigate("markup/$id/$index") },
            )
        }
        composable("crop/{id}/{index}", arguments = pageArgs) { entry ->
            CropScreen(entry.arguments?.getString("id") ?: "", entry.arguments?.getInt("index") ?: 0) { nav.popBackStack() }
        }
        composable("markup/{id}/{index}", arguments = pageArgs) { entry ->
            MarkupScreen(entry.arguments?.getString("id") ?: "", entry.arguments?.getInt("index") ?: 0) { nav.popBackStack() }
        }
        composable("text/{id}/{index}", arguments = pageArgs) { entry ->
            TextEditScreen(entry.arguments?.getString("id") ?: "", entry.arguments?.getInt("index") ?: 0) { nav.popBackStack() }
        }
        composable("organize/{id}", arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
            OrganizeScreen(entry.arguments?.getString("id") ?: "") { nav.popBackStack() }
        }
        composable("assistant/{id}", arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
            val id = entry.arguments?.getString("id") ?: return@composable
            AssistantScreen(
                docId = id,
                onBack = { nav.popBackStack() },
                onOpenPage = { page ->
                    // go back to the document, opened at the cited page
                    nav.navigate("doc/$id?page=$page") {
                        popUpTo("home")
                    }
                },
                onOpenSettings = { nav.navigate("settings") },
            )
        }
        composable("settings") { SettingsScreen { nav.popBackStack() } }
        composable("read/{id}?start={start}", arguments = listOf(navArgument("id") { type = NavType.StringType }, navArgument("start") { type = NavType.StringType; defaultValue = "" })) { entry ->
            val id = entry.arguments?.getString("id") ?: return@composable
            ReaderScreen(
                id,
                start = entry.arguments?.getString("start").orEmpty(),
                onBack = { nav.popBackStack() },
                onOpen = { other -> nav.navigate("read/$other") },
                onEdit = { page -> nav.navigate("pdfedit/$id/$page") },
                onPages = { nav.navigate("pdfpages/$id") },
                onOpenScan = { doc -> nav.navigate("doc/$doc?page=0") },
            )
        }
        composable("pdfedit/{id}/{index}", arguments = pageArgs) { entry ->
            PdfEditScreen(entry.arguments?.getString("id") ?: "", entry.arguments?.getInt("index") ?: 0) { nav.popBackStack() }
        }
        composable("pdfpages/{id}", arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
            PdfPagesScreen(entry.arguments?.getString("id") ?: "", onBack = { nav.popBackStack() }, onOpen = { other -> nav.navigate("read/$other") { popUpTo("home") } })
        }
    }
}
