package com.example.muzea.ui.chat

import com.example.muzea.R
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.muzea.domain.model.Chat
import com.example.muzea.domain.model.Contact
import com.example.muzea.data.repository.ChatMessagesCache
import com.example.muzea.domain.repository.MessageRepository
import com.example.muzea.databinding.FragmentChatListBinding
import com.example.muzea.ui.navigation.navigator
import com.example.muzea.core.Resource
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AlertDialog

@AndroidEntryPoint
class ChatListFragment : Fragment() {

    private var _binding: FragmentChatListBinding? = null
    private val binding get() = _binding!!
    private val viewModel: ChatViewModel by viewModels()

    @Inject
    lateinit var messageRepository: MessageRepository

    @Inject
    lateinit var networkMonitor: com.example.muzea.utils.NetworkMonitor

    private lateinit var adapter: ChatAdapter
    private var membersAdapter: GroupMemberAdapter? = null
    private var membersDialog: AlertDialog? = null
    private var prefetchJob: Job? = null

    /**
     * Текст, которым с приложением поделились снаружи. Пока он не null,
     * список находится в режиме «поделиться»: первый выбранный чат получит
     * этот текст черновиком в поле ввода, после чего режим сбрасывается.
     */
    private var sharedText: String? = null

    /**
     * Последняя ошибка загрузки списка. Показывается вместо пустого состояния,
     * чтобы отличать «чатов нет» от «не удалось загрузить».
     */

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentChatListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupRecyclerView()
        setupSwipeRefresh()
        setupCreateGroupFab()
        observeViewModel()
        observeNetwork()
        loadChats()
        startAutoRefresh()
    }

    private fun startAutoRefresh() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    val status = networkMonitor.status.value
                    delay(
                        when (status.quality) {
                            com.example.muzea.utils.NetworkQuality.GOOD -> AUTO_REFRESH_MS
                            com.example.muzea.utils.NetworkQuality.WEAK -> WEAK_REFRESH_MS
                            com.example.muzea.utils.NetworkQuality.OFFLINE -> OFFLINE_REFRESH_MS
                        }
                    )
                    // Список чатов живёт в скрытой вкладке, пока открыта
                    // переписка: hide() не меняет lifecycle, и без этой проверки
                    // список продолжал бы тянуться каждые 8 секунд за спиной.
                    if (networkMonitor.status.value.online && !isHidden) loadChats()
                }
            }
        }
    }

    private fun observeNetwork() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                networkMonitor.status.collect { status ->
                    val show = status.quality != com.example.muzea.utils.NetworkQuality.GOOD
                    binding.tvNetworkBanner.visibility = if (show) View.VISIBLE else View.GONE
                    if (show) {
                        binding.tvNetworkBanner.setText(
                            if (status.quality == com.example.muzea.utils.NetworkQuality.OFFLINE)
                                R.string.network_offline_banner
                            else R.string.network_slow_banner
                        )
                    }
                }
            }
        }
    }

    private fun setupRecyclerView() {
        adapter = ChatAdapter(
            onItemClick = { chatUuid ->
                openChat(chatUuid)
            }
        )
        binding.recyclerViewChats.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = this@ChatListFragment.adapter
        }
    }

    private fun setupCreateGroupFab() {
        binding.fabCreateGroup.setOnClickListener {
            showCreateGroupDialog()
        }
    }

    /** Включает режим «поделиться»: следующий выбранный чат получит этот текст. */
    fun setSharedText(text: String) {
        sharedText = text
    }

    private fun openChat(chatUuid: String) {
        val chat = adapter.currentList.firstOrNull { it.chatUuid == chatUuid }
        val title = chat?.title?.takeIf { it.isNotBlank() }
            ?: if (chat?.peerDeleted == true) getString(R.string.deleted_user) else "Chat"
        navigationToConversation(chatUuid, title, chat?.avatarUrl, chat?.unreadCount ?: 0L)
    }

    private fun navigationToConversation(
        chatUuid: String,
        title: String,
        avatarUrl: String?,
        unreadCount: Long = 0L
    ) {
        val draft = sharedText
        sharedText = null
        navigator.openConversation(chatUuid, title, avatarUrl, unreadCount, draft)
    }

    private fun setupSwipeRefresh() {
        binding.swipeRefresh.setOnRefreshListener {
            viewModel.loadChats()
            // Скрываем спиннер по завершении запроса, а не по изменению
            // состояния: одинаковый ответ StateFlow не эмитит, и индикатор
            // иначе остаётся крутиться навсегда.
            viewLifecycleOwner.lifecycleScope.launch {
                viewModel.awaitChatsLoaded()
                binding.swipeRefresh.isRefreshing = false
            }
        }
    }

    private fun loadChats() {
        viewModel.loadChats()
    }

    /** Переход из push: обновляем список ещё до открытия переписки. */
    fun refreshChatsNow() {
        viewModel.refreshChats()
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.uiState.collect { renderState(it) }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.createGroupChatResult.collect { result ->
                when (result) {
                    is Resource.Success -> result.data?.let { showAddMembersDialog(it) }
                    is Resource.Error ->
                        Toast.makeText(requireContext(), result.message ?: "Error", Toast.LENGTH_SHORT).show()
                    is Resource.Loading -> Unit
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.contactsResult.collect { result ->
                when (result) {
                    is Resource.Success -> {
                        val adapter = membersAdapter ?: return@collect
                        val contacts = result.data ?: emptyList()
                        if (contacts.isEmpty()) {
                            Toast.makeText(requireContext(), R.string.group_no_contacts, Toast.LENGTH_SHORT).show()
                        }
                        adapter.updateList(contacts)
                        membersDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                    }
                    is Resource.Error ->
                        Toast.makeText(requireContext(), result.message ?: "Error", Toast.LENGTH_SHORT).show()
                    is Resource.Loading -> Unit
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.addParticipantsResult.collect { result ->
                when (result) {
                    is Resource.Success ->
                        Toast.makeText(requireContext(), R.string.group_members_added, Toast.LENGTH_SHORT).show()
                    is Resource.Error ->
                        Toast.makeText(requireContext(), result.message ?: "Error", Toast.LENGTH_SHORT).show()
                    is Resource.Loading -> Unit
                }
            }
        }
    }

    private fun showCreateGroupDialog() {
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.group_name_hint)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.group_create_title)
            .setView(input)
            .setPositiveButton(R.string.action_create, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create()

        input.doOnTextChanged { text, _, _, _ ->
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                ?.isEnabled = !text.isNullOrBlank()
        }

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                ?.setOnClickListener {
                    val title = input.text.toString().trim()
                    if (title.isNotEmpty()) {
                        viewModel.createGroupChat(title, emptyList())
                        dialog.dismiss()
                    }
                }
        }

        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
    }

    private fun showAddMembersDialog(chat: Chat) {
        val recyclerView = RecyclerView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(380)
            )
            layoutManager = LinearLayoutManager(requireContext())
        }
        val adapter = GroupMemberAdapter { }
        membersAdapter = adapter
        recyclerView.adapter = adapter

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(chat.title ?: getString(R.string.group_chat_default))
            .setView(recyclerView)
            .setPositiveButton(R.string.group_add_members) { _, _ ->
                val uuids = adapter.selectedUserUuids.toList()
                if (uuids.isEmpty()) {
                    openGroupChat(chat)
                } else {
                    viewModel.addGroupParticipants(chat.chatUuid, uuids)
                    openGroupChat(chat)
                }
            }
            .setNegativeButton(R.string.action_later) { _, _ ->
                openGroupChat(chat)
            }
            .setOnCancelListener { openGroupChat(chat) }
            .create()
        membersDialog = dialog

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        }

        dialog.setOnDismissListener {
            membersAdapter = null
            membersDialog = null
        }
        dialog.show()
        viewModel.loadContacts()
    }

    private fun openGroupChat(chat: Chat) {
        navigationToConversation(
            chat.chatUuid, chat.title ?: "Group", chat.avatarUrl, chat.unreadCount ?: 0L
        )
    }

    /**
     * Прогрузка переписок в фоне.
     *
     * Пока пользователь смотрит список, по одному в фоне подтягиваем сообщения
     * тех чатов, которых ещё нет в кэше. Тогда при входе переписка показывается
     * мгновенно, а не с индикатором загрузки. Уже закэшированные и уже
     * запущенные чаты пропускаем, список ограничиваем, чтобы не заваливать
     * сервер запросами.
     */
    private fun prefetchChatMessages(chats: List<Chat>) {
        val status = networkMonitor.status.value
        // На слабой/мобильной сети не тянем переписки вперёд: это трафик,
        // который конкурирует с текстом.
        if (status.quality != com.example.muzea.utils.NetworkQuality.GOOD || status.metered) return
        val targets = chats.asSequence()
            .map { it.chatUuid }
            .filter { it.isNotBlank() && !ChatMessagesCache.has(it) }
            .take(MAX_PREFETCH_PER_PASS)
            .toList()

        if (targets.isEmpty() || prefetchJob?.isActive == true) return

        prefetchJob = viewLifecycleOwner.lifecycleScope.launch {
            for (chatUuid in targets) {
                messageRepository.loadMessages(chatUuid).collect { }
                delay(PREFETCH_DELAY_MS)
            }
        }
    }

    /**
     * Единственное место, где состояние списка превращается в видимость view'ов.
     * Решение принимается по данным из [chatListViewState], а не по состоянию
     * адаптера: submitList() обновляет список асинхронно.
     */
    private fun renderState(state: ChatListUiState) {
        binding.swipeRefresh.isRefreshing = false
        adapter.updateList(state.chats)
        prefetchChatMessages(state.chats)

        when (chatListViewState(state.chats, state.isLoading, state.error)) {
            ChatListViewState.LIST -> {
                binding.tvEmpty.visibility = View.GONE
                binding.tvError.visibility = View.GONE
                binding.recyclerViewChats.visibility = View.VISIBLE
                binding.progressBar.visibility = View.GONE
            }

            ChatListViewState.LOADING -> {
                binding.tvEmpty.visibility = View.GONE
                binding.tvError.visibility = View.GONE
                binding.recyclerViewChats.visibility = View.GONE
                binding.progressBar.visibility = View.VISIBLE
            }

            ChatListViewState.ERROR -> {
                binding.tvEmpty.visibility = View.GONE
                binding.tvError.visibility = View.VISIBLE
                binding.tvError.text = state.error
                binding.recyclerViewChats.visibility = View.GONE
                binding.progressBar.visibility = View.GONE
            }

            ChatListViewState.EMPTY -> {
                binding.tvEmpty.visibility = View.VISIBLE
                binding.tvError.visibility = View.GONE
                binding.recyclerViewChats.visibility = View.GONE
                binding.progressBar.visibility = View.GONE
            }
        }

        // Список из кэша остаётся на экране — сообщаем тостом и не затираем его.
        if (state.error != null && state.chats.isNotEmpty()) {
            // На слабой сети не сыпем тостами: для этого есть баннер.
            if (networkMonitor.status.value.quality == com.example.muzea.utils.NetworkQuality.GOOD) {
                Toast.makeText(requireContext(), state.error, Toast.LENGTH_SHORT).show()
            }
            viewModel.chatsErrorShown()
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    /**
     * Возврат из переписки не переводит вкладку в RESUMED — она была скрыта
     * через hide(), поэтому onResume не срабатывает. Без этого счётчик
     * непрочитанных оставался старым до следующего тика автообновления.
     */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && isResumed) viewModel.refreshChats()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshChats()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private companion object {
        private const val AUTO_REFRESH_MS = 8_000L
        private const val WEAK_REFRESH_MS = 30_000L
        private const val OFFLINE_REFRESH_MS = 60_000L
        private const val MAX_PREFETCH_PER_PASS = 20
        private const val PREFETCH_DELAY_MS = 250L
    }
}