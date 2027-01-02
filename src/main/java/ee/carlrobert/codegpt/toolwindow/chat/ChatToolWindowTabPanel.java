// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.chat;


import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.SelectionModel;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.AnimatedIcon;
import com.intellij.ui.JBColor;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.intellij.util.ui.JBUI;
import ee.carlrobert.codegpt.CodeGPTBundle;
import com.intellij.ui.components.ActionLink;
import ee.carlrobert.codegpt.toolwindow.history.TranscriptSearchDialog;
import ee.carlrobert.codegpt.CodeGPTKeys;
import ee.carlrobert.codegpt.EncodingManager;
import ee.carlrobert.codegpt.ReferencedFile;
import ee.carlrobert.codegpt.actions.ActionType;
import ee.carlrobert.codegpt.codecompletions.CompletionProgressNotifier;
import ee.carlrobert.codegpt.completions.ChatCompletionParameters;
import ee.carlrobert.codegpt.completions.ChatError;
import ee.carlrobert.codegpt.completions.CompletionRequestUtil;
import ee.carlrobert.codegpt.settings.models.ModelSettings;
import ee.carlrobert.codegpt.completions.ConversationType;
import ee.carlrobert.codegpt.completions.ToolApprovalMode;
import ee.carlrobert.codegpt.completions.ToolwindowChatCompletionRequestHandler;
import ee.carlrobert.codegpt.conversations.Conversation;
import ee.carlrobert.codegpt.conversations.ConversationAttachedFile;
import ee.carlrobert.codegpt.conversations.ConversationService;
import ee.carlrobert.codegpt.conversations.message.Message;
import ee.carlrobert.codegpt.psistructure.PsiStructureProvider;
import ee.carlrobert.codegpt.psistructure.models.ClassStructure;
import ee.carlrobert.codegpt.settings.service.FeatureType;
import ee.carlrobert.codegpt.toolwindow.ToolWindowInitialState;
import ee.carlrobert.codegpt.toolwindow.PromptSound;
import ee.carlrobert.codegpt.toolwindow.chat.editor.actions.CopyAction;
import ee.carlrobert.codegpt.toolwindow.chat.structure.data.PsiStructureRepository;
import ee.carlrobert.codegpt.toolwindow.chat.structure.data.PsiStructureState;
import ee.carlrobert.codegpt.toolwindow.chat.ui.ChatMessageResponseBody;
import ee.carlrobert.codegpt.toolwindow.chat.ui.ChatToolWindowScrollablePanel;
import ee.carlrobert.codegpt.toolwindow.chat.ui.textarea.TotalTokensDetails;
import ee.carlrobert.codegpt.toolwindow.chat.ui.textarea.TotalTokensPanel;
import ee.carlrobert.codegpt.toolwindow.ui.ChatToolWindowLandingPanel;
import ee.carlrobert.codegpt.toolwindow.ui.ResponseMessagePanel;
import ee.carlrobert.codegpt.toolwindow.ui.UserMessagePanel;
import ee.carlrobert.codegpt.ui.OverlayUtil;
import ee.carlrobert.codegpt.ui.RequestProgressLabel;
import ee.carlrobert.codegpt.ui.textarea.UserInputPanel;
import ee.carlrobert.codegpt.ui.textarea.header.tag.EditorTagDetails;
import ee.carlrobert.codegpt.ui.textarea.header.tag.FileTagDetails;
import ee.carlrobert.codegpt.ui.textarea.header.tag.FolderTagDetails;
import ee.carlrobert.codegpt.ui.textarea.header.tag.GitCommitTagDetails;
import ee.carlrobert.codegpt.ui.textarea.header.tag.PersonaTagDetails;
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagDetails;
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagManager;
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagManagerListener;
import ee.carlrobert.codegpt.util.EditorUtil;
import ee.carlrobert.codegpt.util.coroutines.CoroutineDispatchers;
import java.awt.BorderLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JPanel;
import kotlin.Unit;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class ChatToolWindowTabPanel implements Disposable {

  private static final Logger LOG = Logger.getInstance(ChatToolWindowTabPanel.class);

  private final ChatSession chatSession;

  private final Project project;
  private final JPanel rootPanel;
  private final Conversation conversation;
  private final UserInputPanel userInputPanel;
  private final ConversationService conversationService;
  private final TotalTokensPanel totalTokensPanel;
  private final ChatToolWindowScrollablePanel toolWindowScrollablePanel;
  private final PsiStructureRepository psiStructureRepository;
  private final TagManager tagManager;
  private final JPanel mcpApprovalContainer;
  private @Nullable ToolwindowChatCompletionRequestHandler requestHandler;
  private final RequestProgressLabel loadingLabel;
  private long loadingRequestId;
  private final JPanel queuedMessageContainer;

  public ChatToolWindowTabPanel(@NotNull Project project, ToolWindowInitialState initialState) {
    this.project = project;
    this.conversation = initialState.getConversation();
    this.chatSession = new ChatSession();
    conversationService = ConversationService.getInstance();
    toolWindowScrollablePanel = new ChatToolWindowScrollablePanel();
    tagManager = new TagManager();
    this.psiStructureRepository = new PsiStructureRepository(
        this,
        project,
        tagManager,
        new PsiStructureProvider(),
        new CoroutineDispatchers()
    );

    totalTokensPanel = new TotalTokensPanel(
        conversation,
        EditorUtil.getSelectedEditorSelectedText(project),
        this,
        psiStructureRepository);
    userInputPanel = createUserInputPanel();
    userInputPanel.bindChatSuggestions(conversation);
    initializeConversationAttachedFiles();
    userInputPanel.requestFocus();

    mcpApprovalContainer = new JPanel();
    mcpApprovalContainer.setLayout(new BoxLayout(mcpApprovalContainer, BoxLayout.Y_AXIS));
    mcpApprovalContainer.setBorder(JBUI.Borders.empty());
    mcpApprovalContainer.setOpaque(false);

    queuedMessageContainer = new JPanel();
    queuedMessageContainer.setLayout(new BoxLayout(queuedMessageContainer, BoxLayout.Y_AXIS));
    queuedMessageContainer.setBorder(JBUI.Borders.empty());
    queuedMessageContainer.setOpaque(false);

    loadingLabel = new RequestProgressLabel(new AnimatedIcon.Default());

    rootPanel = createRootPanel();

    if (conversation.getMessages().isEmpty()) {
      displayLandingView();
    } else {
      displayConversation();
    }
  }

  public void dispose() {
    loadingRequestId++;
    loadingLabel.clearStage();
    if (requestHandler != null) {
      requestHandler.cancel();
    }
  }

  public JComponent getContent() {
    return rootPanel;
  }

  public Conversation getConversation() {
    return conversation;
  }

  public ChatSession getChatSession() {
    return chatSession;
  }

  public TotalTokensDetails getTokenDetails() {
    return totalTokensPanel.getTokenDetails();
  }

  private UserInputPanel createUserInputPanel() {
    return new UserInputPanel(
        project,
        totalTokensPanel,
        this,
        FeatureType.CHAT,
        tagManager,
        this::handleSubmit,
        this::handleCancel,
        true,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        conversation::getId);
  }



  public void requestFocusForTextArea() {
    userInputPanel.requestFocus();
  }

  public void addContextTag(TagDetails tag) {
    userInputPanel.addContextTag(tag);
  }

  public void displayLandingView() {
    toolWindowScrollablePanel.displayLandingView(getLandingView());
    totalTokensPanel.updateConversationTokens(conversation);
  }

  public void restoreDraftState(@NotNull ToolWindowInitialState initialState) {
    tagManager.clear();
    initialState.getTags().forEach(userInputPanel::addTag);
    if (initialState.getFirstPrompt() != null) {
      userInputPanel.rememberPrompt(initialState.getFirstPrompt());
    }

    if (initialState.getChatMode() != null) {
      userInputPanel.setChatMode(initialState.getChatMode());
    }
    if (initialState.getTabModelSelectionId() != null) {
      userInputPanel.setTabModelSelectionId(initialState.getTabModelSelectionId());
    }
  }

  public void addSelection(VirtualFile editorFile, SelectionModel selectionModel) {
    userInputPanel.addSelection(editorFile, selectionModel);
  }

  public void addCommitReferences(List<GitCommitTagDetails> gitCommits) {
    userInputPanel.addCommitReferences(gitCommits);
  }

  public List<TagDetails> getSelectedTags() {
    return userInputPanel.getSelectedTags();
  }

  public void addToolCallApprovalPanel(JPanel panel) {
    ApplicationManager.getApplication().invokeLater(() -> {
      if (mcpApprovalContainer.getComponentCount() > 0) {
        mcpApprovalContainer.add(Box.createVerticalStrut(8));
      }

      panel.setAlignmentX(JComponent.LEFT_ALIGNMENT);
      mcpApprovalContainer.add(panel);
      mcpApprovalContainer.revalidate();
      mcpApprovalContainer.repaint();

      updateUserPromptPanel();
    });
  }

  public void addToolCallStatusPanel(JPanel panel) {
    ApplicationManager.getApplication().invokeLater(() -> {
      var lastComponent = toolWindowScrollablePanel.getLastComponent();
      if (lastComponent != null) {
        var lastLastComponent =
            lastComponent.getComponents()[lastComponent.getComponentCount() - 1];
        if (lastLastComponent instanceof ResponseMessagePanel responseMessagePanel) {
          var responseComponent = responseMessagePanel.getResponseComponent();
          if (responseComponent != null) {
            responseComponent.addToolStatusPanel(panel);
          }
        }
      }

      toolWindowScrollablePanel.scrollToBottom();
    });
  }

  private void updateUserPromptPanel() {
    var userPromptPanel = createUserPromptPanel();

    rootPanel.remove(rootPanel.getComponent(rootPanel.getComponentCount() - 1));
    rootPanel.add(createSouthPanel(userPromptPanel), BorderLayout.SOUTH);
    rootPanel.revalidate();
    rootPanel.repaint();
  }

  private ChatCompletionParameters getCallParameters(
      Message message,
      ConversationType conversationType,
      Set<ClassStructure> psiStructure,
      String modelSelectionId
  ) {
    var builder = ChatCompletionParameters.builder(project, conversation, message)
        .sessionId(chatSession.getId())
        .tabModelSelectionId(modelSelectionId)
        .conversationType(conversationType);
    if (conversationType == ConversationType.REVIEW_CHANGES) {
      return builder.build();
    }

    final var selectedTags = tagManager.getTags().stream()
        .filter(TagDetails::getSelected)
        .collect(Collectors.toList());

    builder.referencedFiles(ChatContextSupport.getReferencedFiles(project, selectedTags))
        .history(ChatContextSupport.getHistory(project, selectedTags))
        .psiStructure(psiStructure)
        .chatMode(userInputPanel.getChatMode());

    findTagOfType(selectedTags, PersonaTagDetails.class)
        .ifPresent(tag -> builder.personaDetails(tag.getPersonaDetails()));

    findTagOfType(selectedTags, GitCommitTagDetails.class)
        .ifPresent(tag -> builder.gitDiff(tag.getFullMessage()));

    return builder.build();
  }

  private <T extends TagDetails> Optional<T> findTagOfType(
      List<? extends TagDetails> tags,
      Class<T> tagClass) {
    return tags.stream()
        .filter(tagClass::isInstance)
        .map(tagClass::cast)
        .findFirst();
  }

  private ToolApprovalMode getToolApprovalMode() {
    return ToolApprovalMode.REQUIRE_APPROVAL;
  }

  private void initializeConversationAttachedFiles() {
    restoreConversationAttachedFiles();

    tagManager.addListener(new TagManagerListener() {
      @Override
      public void onTagAdded(@NotNull TagDetails tag) {
        syncConversationAttachedFiles();
      }

      @Override
      public void onTagRemoved(@NotNull TagDetails tag) {
        syncConversationAttachedFiles();
      }

      @Override
      public void onTagSelectionChanged(
          @NotNull TagDetails tag,
          @NotNull SelectionModel selectionModel) {
        syncConversationAttachedFiles();
      }

      @Override
      public void onTagUpdated(@NotNull TagDetails tag) {
        syncConversationAttachedFiles();
      }
    });
  }

  private void restoreConversationAttachedFiles() {
    var attachedFiles = conversation.getAttachedFiles();
    if (attachedFiles == null || attachedFiles.isEmpty()) {
      return;
    }

    attachedFiles.forEach(attachedFile -> {
      var virtualFile = LocalFileSystem.getInstance()
          .refreshAndFindFileByPath(attachedFile.getPath());
      if (virtualFile == null || !virtualFile.isValid()) {
        return;
      }

      TagDetails tagDetails = virtualFile.isDirectory()
          ? new FolderTagDetails(virtualFile)
          : new FileTagDetails(virtualFile);
      tagDetails.setSelected(attachedFile.isSelected());
      userInputPanel.addTag(tagDetails);
    });
  }

  private void syncConversationAttachedFiles() {
    var attachedFiles = collectConversationAttachedFiles();

    if (Objects.equals(conversation.getAttachedFiles(), attachedFiles)) {
      return;
    }

    conversation.setAttachedFiles(attachedFiles);
    conversationService.saveConversation(conversation);
  }

  private List<ConversationAttachedFile> collectConversationAttachedFiles() {
    return userInputPanel.getSelectedTags().stream()
        .sorted(Comparator.comparingLong(TagDetails::getCreatedOn))
        .map(this::toConversationAttachedFile)
        .filter(Objects::nonNull)
        .toList();
  }

  private ConversationAttachedFile toConversationAttachedFile(TagDetails tag) {
    if (tag instanceof EditorTagDetails editorTagDetails) {
      return new ConversationAttachedFile(
          editorTagDetails.getVirtualFile().getPath(),
          tag.getSelected());
    }
    if (tag instanceof FileTagDetails fileTagDetails) {
      return new ConversationAttachedFile(
          fileTagDetails.getVirtualFile().getPath(),
          tag.getSelected());
    }
    if (tag instanceof FolderTagDetails folderTagDetails) {
      return new ConversationAttachedFile(
          folderTagDetails.getFolder().getPath(),
          tag.getSelected());
    }
    return null;
  }

  public void sendMessage(Message message, ConversationType conversationType) {
    sendMessage(message, conversationType, new HashSet<>());
  }

  public void sendMessage(
      Message message,
      ConversationType conversationType,
      Set<ClassStructure> psiStructure
  ) {
    sendMessage(message, conversationType, psiStructure, captureModelSelectionId());
  }

  private String captureModelSelectionId() {
    var overrideId = userInputPanel.getTabModelSelectionId();
    if (overrideId != null) {
      return overrideId;
    }
    var selected = ModelSettings.getInstance().getModelSelection(FeatureType.CHAT);
    return selected == null ? null : selected.getSelectionId();
  }

  void sendMessage(
      Message message,
      ConversationType conversationType,
      Set<ClassStructure> psiStructure,
      String modelSelectionId
  ) {
    sendMessage(message, conversationType, psiStructure, modelSelectionId, null);
  }

  void sendMessage(
      Message message,
      ConversationType conversationType,
      Set<ClassStructure> psiStructure,
      String modelSelectionId,
      ee.carlrobert.codegpt.completions.ImageDetails image
  ) {
    var callParameters = getCallParameters(message, conversationType, psiStructure, modelSelectionId);
    callParameters.setImageDetails(image);
    message.setEphemeralImage(image != null);

    totalTokensPanel.updateConversationTokens(conversation);
    if (callParameters.getReferencedFiles() != null) {
      totalTokensPanel.updateReferencedFilesTokens(
          callParameters.getReferencedFiles().stream().map(ReferencedFile::fileContent).toList());
    }

    var userMessagePanel = createUserMessagePanel(message, callParameters);
    var responseMessagePanel = createResponseMessagePanel(callParameters);

    var messagePanel = toolWindowScrollablePanel.addMessage(message.getId());
    messagePanel.add(userMessagePanel);
    messagePanel.add(responseMessagePanel);

    call(callParameters, responseMessagePanel, userMessagePanel);
  }

  public void clearAllTags() {
    tagManager.clear();
  }

  public void includeFiles(List<VirtualFile> referencedFiles) {
    var visibleReferencedFiles = ChatContextSupport.collectVisibleFiles(project, referencedFiles);

    userInputPanel.includeFiles(new ArrayList<>(visibleReferencedFiles));
    ReadAction.nonBlocking(() -> {
              var encodingManager = EncodingManager.getInstance();
              return visibleReferencedFiles.stream()
                  .filter(file -> !file.isDirectory())
                  .mapToInt(it -> encodingManager.countTokens(ReferencedFile.from(it).fileContent()))
                  .sum();
            }
        )
        .inSmartMode(project)
        .expireWith(project)
        .finishOnUiThread(ModalityState.any(), totalTokensPanel::updateReferencedFilesTokens)
        .submit(AppExecutorUtil.getAppExecutorService());
  }

  private boolean hasReferencedFilePaths(Message message) {
    return message.getReferencedFilePaths() != null && !message.getReferencedFilePaths().isEmpty();
  }

  private boolean hasReferencedFilePaths(Conversation conversation) {
    return conversation.getMessages().stream()
        .anyMatch(
            it -> it.getReferencedFilePaths() != null && !it.getReferencedFilePaths().isEmpty());
  }

  private UserMessagePanel createUserMessagePanel(
      Message message,
      ChatCompletionParameters callParameters) {
    var panel = new UserMessagePanel(project, message, this, true);
    panel.addCopyAction(() -> CopyAction.copyToClipboard(message.getPrompt()));
    if (!message.isEphemeralImage()) {
      panel.addReloadAction(() -> reloadMessage(callParameters, panel));
    }
    panel.addDeleteAction(() -> removeMessage(message.getId(), conversation));
    addPromptActions(panel, message, conversation.getMessages().size());
    return panel;
  }

  private ResponseMessagePanel createResponseMessagePanel(ChatCompletionParameters callParameters) {
    var message = callParameters.getMessage();
    var fileContextIncluded =
        hasReferencedFilePaths(message) || hasReferencedFilePaths(conversation);

    var panel = new ResponseMessagePanel();
    panel.addCopyAction(() -> CopyAction.copyToClipboard(message.getResponse()));
    panel.setResponseContent(new ChatMessageResponseBody(
        project,
        false,
        false,
        message.isWebSearchIncluded(),
        fileContextIncluded,
        false,
        this).withChatFontSize());
    return panel;
  }

  private void reloadMessage(
      ChatCompletionParameters prevParameters,
      UserMessagePanel userMessagePanel) {
    var prevMessage = prevParameters.getMessage();
    ResponseMessagePanel responsePanel = null;
    try {
      responsePanel = toolWindowScrollablePanel.getResponseMessagePanel(prevMessage.getId());
      var responseContent = responsePanel.getResponseComponent();
      if (responseContent != null) {
        responseContent.clear();
      }
      toolWindowScrollablePanel.update();
    } catch (Exception e) {
      throw new RuntimeException("Could not delete the existing message component", e);
    } finally {
      LOG.debug("Reloading message: " + prevMessage.getId());

      if (responsePanel != null) {
        prevMessage.setResponse("");
        if (conversation.getMessages().stream().noneMatch(item -> item.getId().equals(prevMessage.getId()))) {
          conversationService.saveMessage(conversation, prevMessage);
        } else {
          conversationService.saveConversation(conversation);
        }
        call(prevParameters.toBuilder().retry(true).build(), responsePanel, userMessagePanel);
      }

      totalTokensPanel.updateConversationTokens(conversation);

    }
  }

  private void addPromptActions(UserMessagePanel panel, Message message, int submittedAfter) {
    panel.addEditPromptAction(() -> {
      if (userInputPanel.hasDraftOrRun()) {
        OverlayUtil.showNotification("Finish the current request or save your draft before editing.",
            com.intellij.notification.NotificationType.WARNING);
        return;
      }
      panel.editHere(message.getPrompt(), text -> branchFromMessage(message, submittedAfter, text));
    });
    panel.addBranchAction(() -> branchFromMessage(message, submittedAfter, null), () -> true);
  }

  private void branchFromMessage(Message message, int submittedAfter, @Nullable String revised) {
    boolean edit = revised != null;
    if (edit && userInputPanel.hasDraftOrRun()) {
      OverlayUtil.showNotification("Finish the current request or save your draft before editing.",
          com.intellij.notification.NotificationType.WARNING);
      return;
    }
    var manager = project.getService(ChatToolWindowContentManager.class);
    manager.displayChatTab();
    var host = manager.tryFindChatToolWindowPanel();
    if (host.isEmpty()) {
      return;
    }
    var branch = edit || message.getResponse() == null || message.getResponse().isBlank()
        ? java.util.Optional.<Conversation>empty()
        : conversationService.branchAt(conversation, message.getId());
    boolean draft = branch.isEmpty();
    if (draft) {
      branch = conversationService.draftBefore(conversation, message.getId(), submittedAfter);
    }
    if (branch.isEmpty()) {
      OverlayUtil.showNotification("The selected message is no longer available.",
          com.intellij.notification.NotificationType.WARNING);
      return;
    }
    var initial = new ToolWindowInitialState(branch.get(), List.of(), userInputPanel.getChatMode(),
        captureModelSelectionId());
    if (edit) {
      var replacement = new ChatToolWindowTabPanel(project, initial);
      if (host.get().getChatTabbedPane().replaceEditedTab(this, replacement)) {
        replacement.restoreDraftState(initial);
        replacement.userInputPanel.submitEditedPrompt(revised);
      }
      return;
    }
    var next = host.get().createAndSelectConversationTab(initial);
    next.restoreDraftState(initial);
    if (draft) {
      next.userInputPanel.setTextAndFocus(message.getPrompt());
    } else {
      next.requestFocusForTextArea();
    }
  }

  private void removeMessage(UUID messageId, Conversation conversation) {
    toolWindowScrollablePanel.removeMessage(messageId);
    conversation.removeMessage(messageId);
    conversationService.saveConversation(conversation);
    totalTokensPanel.updateConversationTokens(conversation);

    if (conversation.getMessages().isEmpty()) {
      displayLandingView();
    }
  }

  private void call(
      ChatCompletionParameters callParameters,
      ResponseMessagePanel responseMessagePanel,
      UserMessagePanel userMessagePanel) {
    var responseContent = responseMessagePanel.getResponseComponent();
    if (responseContent == null) {
      hideInputLoading();
      return;
    }

    var modelSelectionId = callParameters.getTabModelSelectionId();
    if (modelSelectionId == null
        || ModelSettings.getInstance().getTabModelSelection(FeatureType.CHAT, modelSelectionId) == null) {
      hideInputLoading();
      responseContent.displayMissingCredential();
      return;
    }

    userInputPanel.setSubmitEnabled(false);
    userInputPanel.setStopEnabled(true);
    userMessagePanel.disableActions(List.of("RELOAD", "DELETE"));
    responseMessagePanel.disableActions(List.of("COPY"));
    var requestId = ++loadingRequestId;
    var receivedResponse = new AtomicBoolean();

    requestHandler = new ToolwindowChatCompletionRequestHandler(
        project,
        new ToolWindowCompletionResponseEventListener(
            project,
            userMessagePanel,
            responseMessagePanel,
            totalTokensPanel,
            userInputPanel) {
          @Override
          public void handleMessage(String partialMessage) {
            if (!partialMessage.isEmpty() && receivedResponse.compareAndSet(false, true)) {
              ApplicationManager.getApplication().invokeLater(() -> {
                if (loadingRequestId == requestId) {
                  showInputLoading(CodeGPTBundle.get("requestProgress.generating"));
                }
              });
            }
            super.handleMessage(partialMessage);
          }

          @Override
          public void handleCompleted(String fullMessage, ChatCompletionParameters callParameters) {
            try {
              super.handleCompleted(fullMessage, callParameters);
            } finally {
              finishProgress(requestId, PromptSound.COMPLETE);
            }
          }

          @Override
          public void handleError(ChatError error, Throwable ex) {
            try {
              super.handleError(error, ex);
            } finally {
              finishProgress(requestId, PromptSound.FAILURE);
            }
          }

          @Override
          public void handleTokensExceededPolicyAccepted() {
            call(callParameters, responseMessagePanel, userMessagePanel);
          }
        },
        this);

    loadingLabel.startPrompt(CodeGPTBundle.get("requestProgress.waiting"),
        responseMessagePanel::showPromptDuration);
    rootPanel.revalidate();
    rootPanel.repaint();
    requestHandler.call(callParameters);
  }

  private Unit handleSubmit(String text) {
    toolWindowScrollablePanel.scrollToBottom();
    var modelSelectionId = captureModelSelectionId();
    var image = userInputPanel.submittedImage();

    var application = ApplicationManager.getApplication();
    application.executeOnPooledThread(() -> {
      final Set<ClassStructure> psiStructure;
      if (psiStructureRepository.getStructureState().getValue()
          instanceof PsiStructureState.Content content) {
        psiStructure = content.getElements();
      } else {
        psiStructure = new HashSet<>();
      }

      final var appliedTags = tagManager.getTags().stream()
          .filter(TagDetails::getSelected)
          .collect(Collectors.toList());

      application.invokeLater(() -> {
        var message = ChatContextSupport.buildMessage(project, text, appliedTags);
        sendMessage(message, ConversationType.DEFAULT, psiStructure, modelSelectionId, image);
      });
    });
    return Unit.INSTANCE;
  }

  private Unit handleCancel() {
    if (requestHandler != null) {
      loadingRequestId++;
      requestHandler.cancel();
      hideInputLoading();
      ApplicationManager.getApplication().invokeLater(() -> {
        mcpApprovalContainer.removeAll();
        updateUserPromptPanel();
        userInputPanel.setSubmitEnabled(true);
        CompletionProgressNotifier.update(project, false);
        requestHandler = null;
      });
    }
    return Unit.INSTANCE;
  }

  private JPanel createUserPromptPanel() {
    var panel = new JPanel(new BorderLayout());
    panel.setBorder(JBUI.Borders.compound(
        JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0),
        JBUI.Borders.empty(8)));

    var topContainer = new JPanel();
    topContainer.setLayout(new BoxLayout(topContainer, BoxLayout.Y_AXIS));
    topContainer.setOpaque(false);

    var find = new ActionLink(CodeGPTBundle.get("ui.history.findInConversation"),
        (java.awt.event.ActionListener) event ->
            TranscriptSearchDialog.show(project, toolWindowScrollablePanel));
    find.setIcon(ee.carlrobert.codegpt.ui.PilotIcon.SEARCH);
    find.setAlignmentX(JComponent.LEFT_ALIGNMENT);
    topContainer.add(find);

    if (queuedMessageContainer.getComponentCount() > 0) {
      queuedMessageContainer.setAlignmentX(JComponent.LEFT_ALIGNMENT);
      topContainer.add(queuedMessageContainer);
    }

    if (mcpApprovalContainer.getComponentCount() > 0) {
      mcpApprovalContainer.setAlignmentX(JComponent.LEFT_ALIGNMENT);
      topContainer.add(mcpApprovalContainer);
    }

    panel.add(topContainer, BorderLayout.NORTH);
    panel.add(userInputPanel, BorderLayout.CENTER);
    return panel;
  }

  private JComponent createStatusPanel() {
    var statusPanel = new JPanel(new GridBagLayout());
    statusPanel.setBorder(JBUI.Borders.empty(8));
    statusPanel.setOpaque(false);

    var gbc = new GridBagConstraints();
    gbc.gridx = 0;
    gbc.gridy = 0;
    gbc.anchor = GridBagConstraints.WEST;
    gbc.weightx = 0;
    gbc.fill = GridBagConstraints.NONE;
    statusPanel.add(loadingLabel, gbc);

    gbc.gridx = 1;
    gbc.weightx = 1;
    gbc.fill = GridBagConstraints.HORIZONTAL;
    statusPanel.add(Box.createHorizontalGlue(), gbc);

    gbc.gridx = 2;
    gbc.weightx = 0;
    gbc.anchor = GridBagConstraints.EAST;
    gbc.fill = GridBagConstraints.NONE;
    statusPanel.add(totalTokensPanel, gbc);

    return statusPanel;
  }

  private JComponent createSouthPanel(JComponent userPromptPanel) {
    var southPanel = new JPanel(new BorderLayout());
    southPanel.add(createStatusPanel(), BorderLayout.NORTH);
    southPanel.add(userPromptPanel, BorderLayout.CENTER);
    return southPanel;
  }

  private void showInputLoading(String text) {
    loadingLabel.showStage(text);
    rootPanel.revalidate();
    rootPanel.repaint();
  }

  private void hideInputLoading() {
    loadingLabel.clearStage();
    rootPanel.revalidate();
    rootPanel.repaint();
  }

  private void finishProgress(long requestId, PromptSound sound) {
    ApplicationManager.getApplication().invokeLater(() -> {
      if (loadingRequestId == requestId) {
        loadingRequestId++;
        hideInputLoading();
        if (!project.isDisposed()) sound.notifyUser();
      }
    });
  }

  private void displayConversation() {
    totalTokensPanel.updateConversationTokens(conversation);
    toolWindowScrollablePanel.restoreMessages(conversation.getMessages(), (messagePanel, message) -> {
      messagePanel.add(getUserMessagePanel(message));
      messagePanel.add(getResponseMessagePanel(message));
    });
  }

  private UserMessagePanel getUserMessagePanel(Message message) {
    var userMessagePanel = new UserMessagePanel(project, message, this, true);
    userMessagePanel.addCopyAction(() -> CopyAction.copyToClipboard(message.getPrompt()));
    if (!message.isEphemeralImage()) userMessagePanel.addReloadAction(() -> reloadMessage(
        ChatCompletionParameters.builder(project, conversation, message)
            .conversationType(ConversationType.DEFAULT)
            .tabModelSelectionId(captureModelSelectionId())
            .chatMode(userInputPanel.getChatMode())
            .build(),
        userMessagePanel));
    userMessagePanel.addDeleteAction(() -> removeMessage(message.getId(), conversation));
    addPromptActions(userMessagePanel, message, -1);
    return userMessagePanel;
  }

  private ResponseMessagePanel getResponseMessagePanel(Message message) {
    var response = message.getResponse() == null ? "" : message.getResponse();
    var messageResponseBody =
        new ChatMessageResponseBody(project, false, this).withChatFontSize().withResponse(response);

    var responseMessagePanel = new ResponseMessagePanel();
    responseMessagePanel.setResponseContent(messageResponseBody);
    responseMessagePanel.addCopyAction(() -> CopyAction.copyToClipboard(message.getResponse()));
    return responseMessagePanel;
  }

  private JPanel createRootPanel() {
    var rootPanel = new JPanel(new BorderLayout());
    rootPanel.add(ChatFontSize.createScrollPane(toolWindowScrollablePanel), BorderLayout.CENTER);
    rootPanel.add(createSouthPanel(createUserPromptPanel()), BorderLayout.SOUTH);
    return ee.carlrobert.codegpt.toolwindow.agent.AgentWorkspaceKt.readingColumn(rootPanel);
  }

  private JComponent getLandingView() {
    return new ChatToolWindowLandingPanel((action, locationOnScreen) -> {
      var editor = EditorUtil.getSelectedEditor(project);
      if (editor == null || !editor.getSelectionModel().hasSelection()) {
        OverlayUtil.showWarningBalloon(
            editor == null ? "Unable to locate a selected editor"
                : "Please select a target code before proceeding",
            locationOnScreen);
        return Unit.INSTANCE;
      }

      var formattedCode = CompletionRequestUtil.formatCode(
          editor.getSelectionModel().getSelectedText(),
          editor.getVirtualFile().getPath());
      var message = new Message(action.getPrompt().replace("{SELECTION}", formattedCode));
      sendMessage(message, ConversationType.DEFAULT);
      return Unit.INSTANCE;
    });
  }
}
