package com.example.muzea.ui

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import com.example.muzea.R
import com.example.muzea.data.repository.AppUpdateRepository
import com.example.muzea.domain.repository.ChatSessionRepository
import com.example.muzea.databinding.ActivityMainBinding
import com.example.muzea.ui.chat.ChatConversationFragment
import com.example.muzea.ui.chat.ChatListFragment
import com.example.muzea.ui.chat.GroupSettingsFragment
import com.example.muzea.ui.common.SystemBars
import com.example.muzea.ui.contact.ContactListFragment
import com.example.muzea.ui.news.NewsDetailFragment
import com.example.muzea.ui.news.NewsListFragment
import com.example.muzea.ui.profile.ProfileFragment
import com.example.muzea.ui.navigation.Navigator
import com.example.muzea.ui.video.MiniPlayerController
import com.example.muzea.ui.video.VideoListFragment
import com.example.muzea.ui.video.VideoPlaybackController
import com.example.muzea.core.Resource
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AppCompatActivity(), Navigator {

    private lateinit var binding: ActivityMainBinding

    @Inject
    lateinit var chatSessionRepository: ChatSessionRepository

    @Inject
    lateinit var appUpdateRepository: AppUpdateRepository

    @Inject
    lateinit var videoPlaybackController: VideoPlaybackController

    private lateinit var miniPlayerController: MiniPlayerController
    private var pipPlayerView: PlayerView? = null

    /** Создаём при старте: очередь исходящих сама доотправит накопленное. */
    @Inject
    lateinit var outboxSender: com.example.muzea.data.repository.OutboxSender

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** Ключ последнего обработанного push-перехода: не открываем его повторно при пересоздании. */
    private var handledNotificationKey: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Нижний отступ не добавляем: BottomNavigationView сам учитывает
        // навигационную панель, иначе получится двойной зазор.
        SystemBars.apply(this, applyBottomInset = false)
        miniPlayerController = MiniPlayerController(
            activity = this,
            parent = binding.root,
            playback = videoPlaybackController
        ).also { it.start() }

        requestNotificationPermissionIfNeeded()

        // Показываем первый фрагмент
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .add(
                    R.id.fragment_container,
                    NewsListFragment(),
                    TAB_TAGS.getValue(R.id.newsListFragment)
                )
                .commit()
        }

        setupBottomNavigation()
        setupFragmentInsets()
        supportFragmentManager.addOnBackStackChangedListener { updateBottomNavVisibility() }
        setupUnreadBadge()
        setupUpdateBadge()
        startPresenceHeartbeat()

        // Поделились ссылкой, пока приложение было закрыто. При повороте
        // savedInstanceState != null — режим «поделиться» восстанавливает сам
        // фрагмент чатов, повторно дёргать вкладку не нужно.
        if (savedInstanceState == null) {
            intent.getStringExtra(EXTRA_SHARED_TEXT)?.let(::openChatTabForShare)
        }
        handledNotificationKey = savedInstanceState?.getString(STATE_HANDLED_NOTIFICATION)
        handleNotificationIntent(intent)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (videoPlaybackController.activeVideo.value == null) return
        if (videoPlaybackController.detailVisible.value) return
        enterPictureInPictureMode(
            PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
        )
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        binding.mainContent.visibility =
            if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        if (isInPictureInPictureMode) {
            miniPlayerController.setPipMode(true)
            pipPlayerView?.let { binding.root.removeView(it) }
            val player = videoPlaybackController.player ?: return
            pipPlayerView = PlayerView(this).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                setBackgroundColor(android.graphics.Color.BLACK)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setPlayer(player)
            }
            binding.root.addView(pipPlayerView)
        } else {
            pipPlayerView?.player = null
            pipPlayerView?.let { binding.root.removeView(it) }
            pipPlayerView = null
            miniPlayerController.setPipMode(false)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Поворот/пересоздание Activity не должны обрывать видео; выход из
        // приложения — должны.
        if (isFinishing) videoPlaybackController.close()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_HANDLED_NOTIFICATION, handledNotificationKey)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Поделились, пока приложение уже открыто.
        intent.getStringExtra(EXTRA_SHARED_TEXT)?.let(::openChatTabForShare)
        handleNotificationIntent(intent)
    }

    /** Переход из push: конкретный чат/сообщение или новость. */
    private fun handleNotificationIntent(intent: Intent) {
        // Свои extras (foreground) или исходные data-ключи FCM (фон).
        val chatUuid = intent.getStringExtra(EXTRA_OPEN_CHAT_UUID)
            ?: intent.getStringExtra("chatUuid")
        val newsId = intent.getLongExtra(EXTRA_OPEN_NEWS_ID, -1L)
            .takeIf { it > 0 }
            ?: intent.getStringExtra("newsId")?.toLongOrNull()
            ?: -1L

        // Тот же push уже обработали ранее (например, после поворота экрана).
        val key = when {
            !chatUuid.isNullOrBlank() -> "chat:$chatUuid:${intent.getStringExtra(EXTRA_OPEN_MESSAGE_UUID) ?: intent.getStringExtra("messageUuid")}"
            newsId > 0 -> "news:$newsId"
            else -> null
        }
        if (key != null && key == handledNotificationKey) return
        handledNotificationKey = key

        if (!chatUuid.isNullOrBlank()) {
            binding.bottomNavigation.selectedItemId = R.id.chatFragment
            supportFragmentManager.executePendingTransactions()
            chatListFragment()?.refreshChatsNow()
            openConversation(
                chatUuid = chatUuid,
                title = intent.getStringExtra(EXTRA_OPEN_CHAT_TITLE)
                    ?: intent.getStringExtra("chatTitle")
                    ?: intent.getStringExtra("senderName")
                    ?: "Chat",
                avatarUrl = intent.getStringExtra(EXTRA_OPEN_CHAT_AVATAR)
                    ?: intent.getStringExtra("chatAvatar"),
                unreadCount = intent.getLongExtra(EXTRA_OPEN_CHAT_UNREAD, 0L),
                draftText = null,
                highlightMessageUuid = intent.getStringExtra(EXTRA_OPEN_MESSAGE_UUID)
                    ?: intent.getStringExtra("messageUuid")
            )
            intent.removeExtra(EXTRA_OPEN_CHAT_UUID)
            intent.removeExtra(EXTRA_OPEN_MESSAGE_UUID)
        } else if (newsId > 0) {
            openNewsDetail(newsId)
            intent.removeExtra(EXTRA_OPEN_NEWS_ID)
        }
    }

    /**
     * Открывает вкладку чатов и передаёт в неё ссылку. Клик по любому чату
     * откроет переписку с уже подставленным текстом в поле ввода.
     */
    private fun openChatTabForShare(text: String) {
        binding.bottomNavigation.selectedItemId = R.id.chatFragment
        supportFragmentManager.executePendingTransactions()
        chatListFragment()?.setSharedText(text)
    }

    private fun chatListFragment(): ChatListFragment? =
        supportFragmentManager.findFragmentByTag(TAB_TAGS.getValue(R.id.chatFragment)) as? ChatListFragment

    /**
     * Heartbeat «приложение на переднем плане» на всё приложение.
     *
     * Именно он, а не список контактов, продлевает серверное окно «в сети»:
     * пользователь может час читать новости, ни разу не открыв контакты, и всё
     * это время должен оставаться «в сети». Цикл привязан к STARTED, поэтому в
     * фоне и после сворачивания приложения запросов нет — сервер догасит
     * статус сам по TTL.
     */
    private fun startPresenceHeartbeat() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    chatSessionRepository.sendHeartbeat()
                    delay(HEARTBEAT_INTERVAL_MS)
                }
            }
        }
    }

    private fun setupUnreadBadge() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    refreshUnreadBadge()
                    delay(UNREAD_REFRESH_INTERVAL_MS)
                }
            }
        }
    }

    private suspend fun refreshUnreadBadge() {
        chatSessionRepository.getTotalUnreadCount().collect { result ->
            if (result is Resource.Success) {
                updateChatBadge(result.data ?: 0L)
            }
        }
    }

    private fun updateChatBadge(count: Long) {
        if (count > 0) {
            val badge = binding.bottomNavigation.getOrCreateBadge(R.id.chatFragment)
            badge.isVisible = true
            badge.number = count.coerceAtMost(999).toInt()
        } else {
            binding.bottomNavigation.removeBadge(R.id.chatFragment)
        }
    }

    /**
     * Проверка обновления при запуске приложения. Красная точка на иконке
     * профиля означает «требуется участие пользователя» — есть новый релиз.
     * Точка (без числа) живёт, пока обновление доступно.
     */
    private fun setupUpdateBadge() {
        lifecycleScope.launch { appUpdateRepository.checkForUpdate() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                appUpdateRepository.availableUpdate.collect { update ->
                    updateProfileBadge(update != null)
                }
            }
        }
    }

    private fun updateProfileBadge(visible: Boolean) {
        if (visible) {
            val badge = binding.bottomNavigation.getOrCreateBadge(R.id.profileFragment)
            badge.isVisible = true
            badge.clearNumber()
        } else {
            binding.bottomNavigation.removeBadge(R.id.profileFragment)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun setupBottomNavigation() {
        binding.bottomNavigation.setOnItemSelectedListener { menuItem ->
            showTab(menuItem.itemId)
            true
        }
    }

    /**
     * Когда нижнее меню скрыто (чат), его системный отступ нужно отдать
     * фрагменту, иначе композер уезжает под кнопки навигации.
     */
    private fun setupFragmentInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.fragmentContainer) { view, insets ->
            val navBar = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val hidden = binding.bottomNavigation.visibility == View.GONE
            view.setPadding(0, 0, 0, if (hidden && !imeVisible) navBar else 0)
            insets
        }
    }

    /** На экранах поверх вкладок (чат, настройки группы) нижнее меню не нужно. */
    private fun updateBottomNavVisibility() {
        binding.bottomNavigation.visibility =
            if (supportFragmentManager.backStackEntryCount > 0) View.GONE else View.VISIBLE
        ViewCompat.requestApplyInsets(binding.fragmentContainer)
    }

    /**
     * Переключение вкладок без пересоздания фрагментов.
     *
     * Вкладки один раз добавляются в контейнер и дальше только прячутся и
     * показываются, поэтому их View, адаптеры и прокрутка живут всё время.
     * Переключение мгновенное: пользователь сразу видит уже загруженный список,
     * а данные обновляются в фоне (опрос/onHiddenChanged). Старый вариант с
     * replace() уничтожал View вкладки на каждом переключении и заново грузил
     * контент — отсюда была задержка.
     */
    private fun showTab(itemId: Int) {
        val tag = TAB_TAGS[itemId] ?: return

        // Закрываем экраны, открытые поверх вкладок (новость, чат, настройки
        // группы), чтобы новая вкладка не оказалась под ними.
        supportFragmentManager.popBackStackImmediate(
            null,
            FragmentManager.POP_BACK_STACK_INCLUSIVE
        )

        val fragmentManager = supportFragmentManager
        val target = fragmentManager.findFragmentByTag(tag)
        val transaction = fragmentManager.beginTransaction().setReorderingAllowed(true)

        for ((id, otherTag) in TAB_TAGS) {
            if (id == itemId) continue
            fragmentManager.findFragmentByTag(otherTag)?.let { other ->
                if (!other.isHidden) transaction.hide(other)
            }
        }

        if (target == null) {
            transaction.add(R.id.fragment_container, createTabFragment(itemId), tag)
        } else {
            transaction.show(target)
        }

        transaction.commit()
    }

    override fun openConversation(
        chatUuid: String,
        title: String,
        avatarUrl: String?,
        unreadCount: Long,
        draftText: String?,
        highlightMessageUuid: String?
    ) {
        openDetail(
            ChatConversationFragment.newInstance(
                chatUuid, title, avatarUrl, unreadCount, draftText, highlightMessageUuid
            )
        )
    }

    override fun openGroupSettings(chatUuid: String, title: String, avatarUrl: String?) {
        openDetail(GroupSettingsFragment.newInstance(chatUuid, title, avatarUrl))
    }

    override fun openNewsDetail(newsId: Long) {
        val fragment = NewsDetailFragment().apply {
            arguments = android.os.Bundle().apply { putLong("newsId", newsId) }
        }
        openDetail(fragment)
    }

    override fun back() {
        supportFragmentManager.popBackStack()
        updateBottomNavVisibility()
    }

    /** Открывает экран поверх текущего, пряча видимый фрагмент (вкладку или деталь). */
    private fun openDetail(fragment: Fragment) {
        val fragmentManager = supportFragmentManager
        val transaction = fragmentManager.beginTransaction().setReorderingAllowed(true)
        fragmentManager.fragments
            .filter { it.isAdded && !it.isHidden }
            .forEach { transaction.hide(it) }
        transaction.add(R.id.fragment_container, fragment)
            .addToBackStack(null)
            .commit()
        updateBottomNavVisibility()
    }

    private fun createTabFragment(itemId: Int): Fragment = when (itemId) {
        R.id.newsListFragment -> NewsListFragment()
        R.id.chatFragment -> ChatListFragment()
        R.id.contactFragment -> ContactListFragment()
        R.id.videoListFragment -> VideoListFragment()
        R.id.profileFragment -> ProfileFragment()
        else -> NewsListFragment()
    }

    companion object {
        /** Ссылка (или любой текст), которой поделились с приложением через ACTION_SEND. */
        const val EXTRA_SHARED_TEXT = "extra_shared_text"

        const val EXTRA_OPEN_CHAT_UUID = "open_chat_uuid"
        const val EXTRA_OPEN_CHAT_TITLE = "open_chat_title"
        const val EXTRA_OPEN_CHAT_AVATAR = "open_chat_avatar"
        const val EXTRA_OPEN_CHAT_UNREAD = "open_chat_unread"
        const val EXTRA_OPEN_MESSAGE_UUID = "open_message_uuid"
        const val EXTRA_OPEN_NEWS_ID = "open_news_id"

        private val TAB_TAGS = mapOf(
            R.id.newsListFragment to "tab_news",
            R.id.chatFragment to "tab_chat",
            R.id.contactFragment to "tab_contacts",
            R.id.videoListFragment to "tab_videos",
            R.id.profileFragment to "tab_profile"
        )

        private const val STATE_HANDLED_NOTIFICATION = "state_handled_notification"
        private const val UNREAD_REFRESH_INTERVAL_MS = 10_000L

        /**
         * Интервал heartbeat. Сервер считает пользователя онлайном 45 секунд
         * после последнего heartbeat, поэтому 15 секунд переживают потерю пары
         * запросов в плохой сети и при этом не грузят сервер зря.
         */
        private const val HEARTBEAT_INTERVAL_MS = 15_000L
    }
}