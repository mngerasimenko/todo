package ru.mngerasimenko.todolist.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.mngerasimenko.todolist.config.RedisCacheConfig;
import ru.mngerasimenko.todolist.util.TransactionCommitTestUtils;
import ru.mngerasimenko.todolist.dto.UserDto;
import ru.mngerasimenko.todolist.exception.TokenExpiredException;
import ru.mngerasimenko.todolist.exception.UserNotFoundException;
import ru.mngerasimenko.todolist.mapper.UserMapper;
import ru.mngerasimenko.todolist.model.TaskList;
import ru.mngerasimenko.todolist.model.TaskListRole;
import ru.mngerasimenko.todolist.model.TaskListUser;
import ru.mngerasimenko.todolist.model.TaskListUserId;
import ru.mngerasimenko.todolist.model.User;
import ru.mngerasimenko.todolist.repository.TaskListRepository;
import ru.mngerasimenko.todolist.repository.TaskListUserRepository;
import ru.mngerasimenko.todolist.repository.TodoRepository;
import ru.mngerasimenko.todolist.repository.UserRepository;
import ru.mngerasimenko.todolist.settings.EmailProperties;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserServiceImplTest {

    @Mock
    private UserRepository repository;

    @Mock
    private UserMapper mapper;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private EmailService emailService;

    @Mock
    private EmailProperties emailProperties;

    @Mock
    private TaskListUserRepository taskListUserRepository;

    @Mock
    private TaskListRepository taskListRepository;

    @Mock
    private TodoRepository todoRepository;

    @Mock
    private ru.mngerasimenko.todolist.crypto.CryptoService cryptoService;

    @Mock
    private org.springframework.cache.CacheManager cacheManager;

    @Mock
    private RefreshTokenService refreshTokenService;

    @InjectMocks
    private UserServiceImpl userService;

    private User user;
    private UserDto userDto;


    @BeforeEach
    void setUp() {
        user = new User();
        user.setId(1L);
        user.setAuthId("AuthId");
        user.setName("user");
        user.setEmail("user@mail.ru");
        user.setPassword("password");

        userDto = new UserDto();
        userDto.setId(1L);
        userDto.setAuthId("AuthId");
        userDto.setName("user");
        userDto.setEmail("user@mail.ru");
        userDto.setPassword("password");

        // CryptoService: blindIndex возвращает email как есть (для тестов без шифрования)
        lenient().when(cryptoService.blindIndex(anyString())).thenAnswer(invocation -> invocation.getArgument(0));

        // Мок для создания токена верификации в createUser
        lenient().when(emailProperties.getVerificationTokenTtlHours()).thenReturn(24);
    }

    @Test
    void delete_WithExistingId_DeletesUser() {
        // Пользователь без списков
        User deletedUser = new User();
        deletedUser.setId(0L);
        when(repository.findById(1L)).thenReturn(Optional.of(user));
        when(taskListUserRepository.findByUserId(1L)).thenReturn(List.of());
        when(repository.findById(0L)).thenReturn(Optional.of(deletedUser));

        userService.delete(1L);

        verify(repository, times(1)).findById(1L);
        verify(taskListUserRepository, times(1)).findByUserId(1L);
        verify(todoRepository, times(1)).reassignUser(1L, 0L);
        verify(todoRepository, times(1)).reassignCompletorUser(1L, 0L);
        verify(repository, times(1)).deleteById(1L);
    }

    @Test
    void delete_SoleListMember_DeletesListEntirely() {
        // Пользователь — единственный участник списка → удаляем список целиком
        User deletedUser = new User();
        deletedUser.setId(0L);

        TaskList list = new TaskList();
        list.setId(10L);

        TaskListUser membership = new TaskListUser();
        membership.setTaskList(list);
        membership.setUser(user);
        membership.setRole(TaskListRole.ADMIN);

        when(repository.findById(1L)).thenReturn(Optional.of(user));
        when(taskListUserRepository.findByUserId(1L)).thenReturn(List.of(membership));
        when(taskListUserRepository.findByIdListId(10L)).thenReturn(List.of(membership));
        when(repository.findById(0L)).thenReturn(Optional.of(deletedUser));

        userService.delete(1L);

        // Список удалён целиком
        verify(todoRepository).deleteByListId(10L);
        verify(taskListUserRepository).deleteByListId(10L);
        verify(taskListRepository).deleteByListId(10L);
        // Приватные задачи отдельно не удалялись (весь список удалён)
        verify(todoRepository, never()).deletePrivateTodosByListIdAndUserId(anyLong(), anyLong());
        verify(repository).deleteById(1L);
    }

    @Test
    void delete_AdminWithOtherMembers_TransfersAdminRole() {
        // Пользователь — ADMIN списка с другими участниками → передаём ADMIN
        User deletedUser = new User();
        deletedUser.setId(0L);

        User otherUser = new User();
        otherUser.setId(2L);

        TaskList list = new TaskList();
        list.setId(10L);

        TaskListUser adminMembership = new TaskListUser();
        adminMembership.setTaskList(list);
        adminMembership.setUser(user);
        adminMembership.setRole(TaskListRole.ADMIN);

        TaskListUser otherMembership = new TaskListUser();
        otherMembership.setTaskList(list);
        otherMembership.setUser(otherUser);
        otherMembership.setRole(TaskListRole.USER);

        when(repository.findById(1L)).thenReturn(Optional.of(user));
        when(taskListUserRepository.findByUserId(1L)).thenReturn(List.of(adminMembership));
        when(taskListUserRepository.findByIdListId(10L)).thenReturn(List.of(adminMembership, otherMembership));
        when(repository.findById(0L)).thenReturn(Optional.of(deletedUser));

        userService.delete(1L);

        // ADMIN передан другому участнику
        assertThat(otherMembership.getRole()).isEqualTo(TaskListRole.ADMIN);
        // Приватные задачи удалены, связь удалена
        verify(todoRepository).deletePrivateTodosByListIdAndUserId(10L, 1L);
        verify(taskListUserRepository).deleteByListIdAndUserId(10L, 1L);
        // Список НЕ удалён
        verify(taskListRepository, never()).deleteByListId(10L);
        verify(repository).deleteById(1L);
    }

    @Test
    void delete_UserInMultipleLists_HandlesEachList() {
        // Пользователь в двух списках: один пустой, другой с участниками
        User deletedUser = new User();
        deletedUser.setId(0L);

        User otherUser = new User();
        otherUser.setId(2L);

        TaskList list1 = new TaskList();
        list1.setId(10L);
        TaskList list2 = new TaskList();
        list2.setId(20L);

        // Список 1: единственный участник
        TaskListUser membership1 = new TaskListUser();
        membership1.setTaskList(list1);
        membership1.setUser(user);
        membership1.setRole(TaskListRole.ADMIN);

        // Список 2: есть другой участник
        TaskListUser membership2 = new TaskListUser();
        membership2.setTaskList(list2);
        membership2.setUser(user);
        membership2.setRole(TaskListRole.USER);

        TaskListUser otherMembership = new TaskListUser();
        otherMembership.setTaskList(list2);
        otherMembership.setUser(otherUser);
        otherMembership.setRole(TaskListRole.ADMIN);

        when(repository.findById(1L)).thenReturn(Optional.of(user));
        when(taskListUserRepository.findByUserId(1L)).thenReturn(List.of(membership1, membership2));
        when(taskListUserRepository.findByIdListId(10L)).thenReturn(List.of(membership1));
        when(taskListUserRepository.findByIdListId(20L)).thenReturn(List.of(membership2, otherMembership));
        when(repository.findById(0L)).thenReturn(Optional.of(deletedUser));

        userService.delete(1L);

        // Список 1: удалён целиком
        verify(todoRepository).deleteByListId(10L);
        verify(taskListUserRepository).deleteByListId(10L);
        verify(taskListRepository).deleteByListId(10L);

        // Список 2: приватные удалены, связь удалена, список остался
        verify(todoRepository).deletePrivateTodosByListIdAndUserId(20L, 1L);
        verify(taskListUserRepository).deleteByListIdAndUserId(20L, 1L);
        verify(taskListRepository, never()).deleteByListId(20L);

        // Публичные задачи переназначены
        verify(todoRepository).reassignUser(1L, 0L);
        verify(todoRepository).reassignCompletorUser(1L, 0L);
        verify(repository).deleteById(1L);
    }

    @Test
    void delete_WithNonExistentId_ThrowsUserNotFoundException() {
        when(repository.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> userService.delete(999L))
                .isInstanceOf(UserNotFoundException.class)
                .hasMessage("User not found with id: 999");

        verify(repository, times(1)).findById(999L);
        verify(repository, never()).deleteById(anyLong());
    }

    // getUserByUserName и existsByUserName удалены — имя зашифровано, методы убраны

    @Test
    void getUserByAuthId_WithValidAuthId_ReturnsUserDto() {
        when(repository.getUserByAuthId("AuthId")).thenReturn(user);
        when(mapper.toDto(user)).thenReturn(userDto);

        UserDto result = userService.getUserByAuthId("AuthId");

        assertThat(result).isEqualTo(userDto);
        verify(repository, times(1)).getUserByAuthId("AuthId");
        verify(mapper, times(1)).toDto(user);
    }

    @Test
    void getUserByAuthId_WithBlankAuthId_ReturnsNull() {
        UserDto result = userService.getUserByAuthId("   ");

        assertThat(result).isNull();
        verify(repository, never()).getUserByAuthId(anyString());
    }

    @Test
    void getUserByAuthId_WithNullAuthId_ReturnsNull() {
        UserDto result = userService.getUserByAuthId(null);

        assertThat(result).isNull();
        verify(repository, never()).getUserByAuthId(anyString());
    }

    @Test
    void createUser_WithNewUser_ReturnsCreatedUserDto() {
        UserDto newUserDto = new UserDto();
        newUserDto.setName("newuser");
        newUserDto.setEmail("new@mail.ru");
        newUserDto.setPassword("newpass");

        User newUser = new User();
        newUser.setName("newuser");
        newUser.setEmail("new@mail.ru");
        newUser.setPassword("newpass");

        User savedUser = new User();
        savedUser.setId(2L);
        savedUser.setName("newuser");
        savedUser.setEmail("new@mail.ru");
        savedUser.setPassword("newpass");
        savedUser.setAuthId("generated-auth-id");

        when(mapper.toEntity(newUserDto)).thenReturn(newUser);
        when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$encodedPassword");
        when(repository.saveAndFlush(any(User.class))).thenReturn(savedUser);
        when(mapper.toDto(savedUser)).thenReturn(newUserDto);

        UserDto result = userService.createUser(newUserDto);

        assertThat(result).isEqualTo(newUserDto);
        verify(repository, times(1)).saveAndFlush(any(User.class));
        verify(mapper, times(1)).toDto(savedUser);
        verify(passwordEncoder, times(1)).encode(anyString());
    }

    // ===== письмо верификации — strictly after commit =====

    /**
     * Регистрация: письмо с токеном верификации обязано уходить ТОЛЬКО после фиксации
     * транзакции. Сейчас оно отправляется сразу после saveAndFlush, то есть до коммита;
     * {@code @Async} ставит его в пул немедленно, и откат оставит получателя с письмом
     * и мёртвым токеном — того же класса дефект, что закрывал job 488.
     */
    @Test
    void createUser_WithActiveTransaction_SendsVerificationEmailOnlyAfterCommit() {
        TransactionSynchronizationManager.initSynchronization();
        try {
            UserDto newUserDto = new UserDto();
            newUserDto.setName("newuser");
            newUserDto.setEmail("new@mail.ru");
            newUserDto.setPassword("newpass");

            User newUser = new User();
            newUser.setName("newuser");
            newUser.setEmail("new@mail.ru");
            newUser.setPassword("newpass");

            User savedUser = new User();
            savedUser.setId(2L);
            savedUser.setName("newuser");
            savedUser.setEmail("new@mail.ru");
            savedUser.setPassword("newpass");
            savedUser.setAuthId("generated-auth-id");
            savedUser.setPreferredEmailLocale("ru");

            when(mapper.toEntity(newUserDto)).thenReturn(newUser);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$encodedPassword");
            when(repository.saveAndFlush(any(User.class))).thenReturn(savedUser);
            when(mapper.toDto(savedUser)).thenReturn(newUserDto);

            userService.createUser(newUserDto);

            // До коммита письма быть не должно: отозвать отправленное нельзя.
            verifyNoInteractions(emailService);

            TransactionCommitTestUtils.driveCommit();

            verify(emailService, times(1)).sendVerificationEmail(eq("new@mail.ru"), anyString(), eq("ru"));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    /**
     * Критерий приёмки, а не «ещё не отправлено»: при ОТКАТЕ письма нет никогда.
     * Драйвер зовёт {@code beforeCommit}, поэтому мутант «отправка в beforeCommit»
     * тоже ловится: в Spring эта фаза успевает отработать на проигравшей транзакции.
     */
    @ParameterizedTest
    @ValueSource(ints = {org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK,
            org.springframework.transaction.support.TransactionSynchronization.STATUS_UNKNOWN})
    void createUser_TransactionNotCommitted_SendsNoVerificationEmail(int status) {
        TransactionSynchronizationManager.initSynchronization();
        try {
            UserDto newUserDto = new UserDto();
            newUserDto.setName("newuser");
            newUserDto.setEmail("new@mail.ru");
            newUserDto.setPassword("newpass");

            User newUser = new User();
            newUser.setName("newuser");
            newUser.setEmail("new@mail.ru");
            newUser.setPassword("newpass");

            User savedUser = new User();
            savedUser.setId(2L);
            savedUser.setName("newuser");
            savedUser.setEmail("new@mail.ru");
            savedUser.setPreferredEmailLocale("ru");

            when(mapper.toEntity(newUserDto)).thenReturn(newUser);
            when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$encodedPassword");
            when(repository.saveAndFlush(any(User.class))).thenReturn(savedUser);

            userService.createUser(newUserDto);
            TransactionCommitTestUtils.driveRollback(status);

            verifyNoInteractions(emailService);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    /**
     * Смена email: письмо верификации на новый адрес — тоже только после коммита.
     * Откат оставил бы пользователя с письмом на адрес, который в БД не сохранился.
     */
    @Test
    void changeEmail_WithActiveTransaction_SendsVerificationEmailOnlyAfterCommit() {
        TransactionSynchronizationManager.initSynchronization();
        try {
            User foundUser = new User();
            foundUser.setId(1L);
            foundUser.setEmail("old@mail.ru");
            foundUser.setEmailVerified(true);
            foundUser.setPreferredEmailLocale("ru");

            when(repository.findById(1L)).thenReturn(Optional.of(foundUser));
            when(repository.findByEmailHash("new@mail.ru")).thenReturn(null);
            when(repository.saveAndFlush(any(User.class))).thenReturn(foundUser);

            userService.changeEmail(1L, "new@mail.ru");

            verifyNoInteractions(emailService);

            TransactionCommitTestUtils.driveCommit();

            verify(emailService, times(1)).sendVerificationEmail(eq("new@mail.ru"), anyString(), eq("ru"));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK,
            org.springframework.transaction.support.TransactionSynchronization.STATUS_UNKNOWN})
    void changeEmail_TransactionNotCommitted_SendsNoVerificationEmail(int status) {
        TransactionSynchronizationManager.initSynchronization();
        try {
            User foundUser = new User();
            foundUser.setId(1L);
            foundUser.setEmail("old@mail.ru");
            foundUser.setEmailVerified(true);
            foundUser.setPreferredEmailLocale("ru");

            when(repository.findById(1L)).thenReturn(Optional.of(foundUser));
            when(repository.findByEmailHash("new@mail.ru")).thenReturn(null);
            when(repository.saveAndFlush(any(User.class))).thenReturn(foundUser);

            userService.changeEmail(1L, "new@mail.ru");
            TransactionCommitTestUtils.driveRollback(status);

            verifyNoInteractions(emailService);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void createUser_WithDuplicateEmailOrName_ThrowsIllegalArgumentException() {
        // Уникальность гарантирует БД — saveAndFlush бросает DataIntegrityViolationException
        UserDto existingUserDto = new UserDto();
        existingUserDto.setName("existing");
        existingUserDto.setEmail("existing@mail.ru");
        existingUserDto.setPassword("pass12345");

        User existingUser = new User();
        existingUser.setName("existing");
        existingUser.setEmail("existing@mail.ru");
        existingUser.setPassword("pass12345"); // mapper устанавливает пароль из DTO

        when(mapper.toEntity(existingUserDto)).thenReturn(existingUser);
        when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$hash");
        when(repository.saveAndFlush(any(User.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate key"));

        assertThatThrownBy(() -> userService.createUser(existingUserDto))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Не удалось создать аккаунт");
    }

    @Test
    void createUser_WithNullAuthId_GeneratesNewAuthId() {
        UserDto newUserDto = new UserDto();
        newUserDto.setName("newuser");
        newUserDto.setEmail("new@mail.ru");
        newUserDto.setPassword("newpass");
        newUserDto.setAuthId(null);

        User newUser = new User();
        newUser.setName("newuser");
        newUser.setEmail("new@mail.ru");
        newUser.setPassword("newpass");
        newUser.setAuthId(null);

        when(mapper.toEntity(newUserDto)).thenReturn(newUser);
        when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$encodedPassword");
        when(repository.saveAndFlush(any(User.class))).thenAnswer(invocation -> {
            User saved = invocation.getArgument(0);
            saved.setId(2L);
            if (saved.getAuthId() == null) {
                saved.setAuthId(UUID.randomUUID().toString());
            }
            return saved;
        });
        when(mapper.toDto(any(User.class))).thenAnswer(invocation -> {
            User u = invocation.getArgument(0);
            UserDto dto = new UserDto();
            dto.setId(u.getId());
            dto.setName(u.getName());
            dto.setEmail(u.getEmail());
            dto.setPassword(u.getPassword());
            dto.setAuthId(u.getAuthId());
            return dto;
        });

        UserDto result = userService.createUser(newUserDto);

        assertThat(result.getAuthId()).isNotNull();
        assertThat(result.getAuthId()).isNotEmpty();
        verify(repository, times(1)).saveAndFlush(any(User.class));
    }

    @Test
    void updateUser_WithValidIdAndDto_ReturnsUpdatedUserDto() {
        UserDto updatedDto = new UserDto();
        updatedDto.setName("updated");
        updatedDto.setEmail("updated@mail.ru");
        updatedDto.setPassword("newpass");

        User existingUser = new User();
        existingUser.setId(1L);
        existingUser.setName("old");
        existingUser.setEmail("old@mail.ru");
        existingUser.setPassword("oldpass");

        User updatedUser = new User();
        updatedUser.setId(1L);
        updatedUser.setName("updated");
        updatedUser.setEmail("updated@mail.ru");
        updatedUser.setPassword("newpass");

        when(repository.findById(1L)).thenReturn(Optional.of(existingUser));
        when(repository.findByEmailHash("updated@mail.ru")).thenReturn(null);
        when(passwordEncoder.encode(anyString())).thenReturn("$2a$10$encodedPassword");
        when(repository.save(any(User.class))).thenReturn(updatedUser);
        when(mapper.toDto(updatedUser)).thenReturn(updatedDto);

        UserDto result = userService.updateUser(1L, updatedDto);

        assertThat(result).isEqualTo(updatedDto);
        verify(repository, times(1)).save(any(User.class));
        verify(repository, times(1)).findById(1L);
        verify(passwordEncoder, times(1)).encode(anyString());
    }

    @Test
    void updateUser_WithNonExistentId_ThrowsUserNotFoundException() {
        UserDto updatedDto = new UserDto();
        updatedDto.setName("updated");
        updatedDto.setEmail("updated@mail.ru");
        updatedDto.setPassword("newpass");

        when(repository.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> userService.updateUser(999L, updatedDto))
                .isInstanceOf(UserNotFoundException.class)
                .hasMessage("User not found with id: 999");

        verify(repository, never()).save(any(User.class));
    }

    @Test
    void updateUser_WithExistingEmail_ThrowsIllegalArgumentException() {
        UserDto updatedDto = new UserDto();
        updatedDto.setName("updated");
        updatedDto.setEmail("existing@mail.ru");
        updatedDto.setPassword("newpass");

        User existingUser = new User();
        existingUser.setId(1L);
        existingUser.setName("old");
        existingUser.setEmail("old@mail.ru");
        existingUser.setPassword("oldpass");

        User existingEmailUser = new User();
        existingEmailUser.setEmail("existing@mail.ru");

        when(repository.findById(1L)).thenReturn(Optional.of(existingUser));
        when(repository.findByEmailHash("existing@mail.ru")).thenReturn(existingEmailUser);

        assertThatThrownBy(() -> userService.updateUser(1L, updatedDto))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Email existing@mail.ru is already taken");

        verify(repository, never()).save(any(User.class));
    }

    @Test
    void getUserById_WithValidId_ReturnsUserDto() {
        when(repository.getUserById(1L)).thenReturn(user);
        when(mapper.toDto(user)).thenReturn(userDto);

        UserDto result = userService.getUserById(1L);

        assertThat(result).isEqualTo(userDto);
        verify(repository, times(1)).getUserById(1L);
        verify(mapper, times(1)).toDto(user);
    }

    @Test
    void getUserById_WithNonExistentId_ThrowsUserNotFoundException() {
        when(repository.getUserById(999L)).thenReturn(null);

        assertThatThrownBy(() -> userService.getUserById(999L))
                .isInstanceOf(UserNotFoundException.class)
                .hasMessage("User not found with id: 999");

        verify(repository, times(1)).getUserById(999L);
    }

    @Test
    void existsByEmail_WithExistingEmail_ReturnsTrue() {
        when(repository.findByEmailHash("test@mail.ru")).thenReturn(user);

        boolean result = userService.existsByEmail("test@mail.ru");

        assertThat(result).isTrue();
        verify(repository, times(1)).findByEmailHash("test@mail.ru");
    }

    @Test
    void existsByEmail_WithNonExistentEmail_ReturnsFalse() {
        when(repository.findByEmailHash("nonexistent@mail.ru")).thenReturn(null);

        boolean result = userService.existsByEmail("nonexistent@mail.ru");

        assertThat(result).isFalse();
        verify(repository, times(1)).findByEmailHash("nonexistent@mail.ru");
    }


    @Test
    void updateColors_WithValidId_ReturnsUpdatedUserDto() {
        User existingUser = new User();
        existingUser.setId(1L);
        existingUser.setName("user");
        existingUser.setEmail("user@mail.ru");
        existingUser.setPassword("$2a$10$hash");
        existingUser.setCreatedTaskColor("#4285F4");
        existingUser.setCompletedTaskColor("#34A853");

        User savedUser = new User();
        savedUser.setId(1L);
        savedUser.setName("user");
        savedUser.setEmail("user@mail.ru");
        savedUser.setPassword("$2a$10$hash");
        savedUser.setCreatedTaskColor("#FF0000");
        savedUser.setCompletedTaskColor("#00FF00");

        UserDto updatedDto = new UserDto();
        updatedDto.setId(1L);
        updatedDto.setCreatedTaskColor("#FF0000");
        updatedDto.setCompletedTaskColor("#00FF00");

        when(repository.findById(1L)).thenReturn(java.util.Optional.of(existingUser));
        when(repository.save(any(User.class))).thenReturn(savedUser);
        when(mapper.toDto(savedUser)).thenReturn(updatedDto);

        // Мокируем кэши — проверяем что evictUserCache очищает оба кэша по email
        org.springframework.cache.Cache mockUsersMe = mock(org.springframework.cache.Cache.class);
        org.springframework.cache.Cache mockUserAuth = mock(org.springframework.cache.Cache.class);
        when(cacheManager.getCache(ru.mngerasimenko.todolist.config.RedisCacheConfig.USERS_ME))
                .thenReturn(mockUsersMe);
        when(cacheManager.getCache(ru.mngerasimenko.todolist.config.RedisCacheConfig.USER_AUTH))
                .thenReturn(mockUserAuth);

        UserDto result = userService.updateColors(1L, "#FF0000", "#00FF00");

        assertThat(result).isNotNull();
        assertThat(result.getCreatedTaskColor()).isEqualTo("#FF0000");
        assertThat(result.getCompletedTaskColor()).isEqualTo("#00FF00");
        verify(repository, times(1)).findById(1L);
        verify(repository, times(1)).save(existingUser);
        // В unit-тесте TransactionSynchronizationManager неактивен — evict вызывается сразу
        verify(mockUsersMe).evict("user@mail.ru");
        verify(mockUserAuth).evict("user@mail.ru");
    }

    @Test
    void updateColors_WithNonExistentId_ThrowsUserNotFoundException() {
        when(repository.findById(999L)).thenReturn(java.util.Optional.empty());

        assertThatThrownBy(() -> userService.updateColors(999L, "#FF0000", "#00FF00"))
                .isInstanceOf(ru.mngerasimenko.todolist.exception.UserNotFoundException.class)
                .hasMessage("User not found with id: 999");

        verify(repository, never()).save(any(User.class));
        // При исключении evict кэша не должен вызываться
        verify(cacheManager, never()).getCache(anyString());
    }

    // ===== verifyEmail =====

    @Test
    void verifyEmail_WithValidToken_SetsEmailVerifiedAndClearsToken() {
        // Подготавливаем пользователя с валидным токеном
        String rawToken = "valid-token-123";
        String tokenHash = UserServiceImpl.sha256(rawToken);
        User foundUser = new User();
        foundUser.setId(1L);
        foundUser.setEmailVerified(false);
        foundUser.setEmailVerificationToken(tokenHash);
        foundUser.setEmailVerificationExpiresAt(LocalDateTime.now().plusHours(1));

        when(repository.findByEmailVerificationToken(tokenHash)).thenReturn(foundUser);
        when(repository.save(any(User.class))).thenReturn(foundUser);

        userService.verifyEmail(rawToken);

        assertThat(foundUser.isEmailVerified()).isTrue();
        assertThat(foundUser.getEmailVerificationToken()).isNull();
        assertThat(foundUser.getEmailVerificationExpiresAt()).isNull();
        verify(repository, times(1)).findByEmailVerificationToken(tokenHash);
        verify(repository, times(1)).save(foundUser);
    }

    @Test
    void verifyEmail_WithInvalidToken_ThrowsTokenExpiredException() {
        // Токен не найден в БД
        String rawToken = "invalid-token";
        String tokenHash = UserServiceImpl.sha256(rawToken);

        when(repository.findByEmailVerificationToken(tokenHash)).thenReturn(null);

        assertThatThrownBy(() -> userService.verifyEmail(rawToken))
                .isInstanceOf(TokenExpiredException.class)
                .hasMessage("Невалидный токен верификации");

        verify(repository, never()).save(any(User.class));
    }

    @Test
    void verifyEmail_WithExpiredToken_ThrowsTokenExpiredException() {
        // Токен найден, но срок истёк
        String rawToken = "expired-token";
        String tokenHash = UserServiceImpl.sha256(rawToken);
        User foundUser = new User();
        foundUser.setId(1L);
        foundUser.setEmailVerified(false);
        foundUser.setEmailVerificationToken(tokenHash);
        foundUser.setEmailVerificationExpiresAt(LocalDateTime.now().minusHours(1));

        when(repository.findByEmailVerificationToken(tokenHash)).thenReturn(foundUser);

        assertThatThrownBy(() -> userService.verifyEmail(rawToken))
                .isInstanceOf(TokenExpiredException.class)
                .hasMessage("Токен верификации истёк");

        verify(repository, never()).save(any(User.class));
    }

    // ===== resendVerificationEmail =====

    @Test
    void resendVerificationEmail_WithUnverifiedUser_GeneratesNewTokenAndSendsEmail() {
        // Пользователь найден, email не подтверждён.
        // preferredEmailLocale явно "en" — sanity-check что сервис прокидывает
        // именно сохранённую у юзера локаль в EmailService (не fallback "ru").
        User foundUser = new User();
        foundUser.setId(1L);
        foundUser.setEmail("user@mail.ru");
        foundUser.setEmailVerified(false);
        foundUser.setPreferredEmailLocale("en");

        when(repository.findById(1L)).thenReturn(Optional.of(foundUser));
        when(emailProperties.getVerificationTokenTtlHours()).thenReturn(24);
        when(repository.save(any(User.class))).thenReturn(foundUser);

        userService.resendVerificationEmail(1L);

        // Проверяем что токен был обновлён
        assertThat(foundUser.getEmailVerificationToken()).isNotNull();
        assertThat(foundUser.getEmailVerificationExpiresAt()).isNotNull();
        assertThat(foundUser.getEmailVerificationExpiresAt()).isAfter(LocalDateTime.now());
        verify(repository, times(1)).findById(1L);
        verify(repository, times(1)).save(foundUser);

        // Captor: гарантируем что user.preferredEmailLocale прокинулась в EmailService.
        // Если кто-то в будущем замёнит вызов на hardcoded "ru" или null — этот тест упадёт.
        ArgumentCaptor<String> localeCaptor = ArgumentCaptor.forClass(String.class);
        verify(emailService, times(1))
                .sendVerificationEmail(eq("user@mail.ru"), anyString(), localeCaptor.capture());
        assertThat(localeCaptor.getValue()).isEqualTo("en");
    }

    @Test
    void resendVerificationEmail_WithNonExistentUser_ThrowsUserNotFoundException() {
        when(repository.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> userService.resendVerificationEmail(999L))
                .isInstanceOf(UserNotFoundException.class)
                .hasMessage("User not found with id: 999");

        verify(repository, never()).save(any(User.class));
        verify(emailService, never()).sendVerificationEmail(anyString(), anyString(), anyString());
    }

    @Test
    void resendVerificationEmail_WithAlreadyVerifiedEmail_ThrowsIllegalArgumentException() {
        // Пользователь найден, email уже подтверждён
        User foundUser = new User();
        foundUser.setId(1L);
        foundUser.setEmail("user@mail.ru");
        foundUser.setEmailVerified(true);

        when(repository.findById(1L)).thenReturn(Optional.of(foundUser));

        assertThatThrownBy(() -> userService.resendVerificationEmail(1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Email уже подтверждён");

        verify(repository, never()).save(any(User.class));
        verify(emailService, never()).sendVerificationEmail(anyString(), anyString(), anyString());
    }

    // ===== initiatePasswordReset =====

    @Test
    void initiatePasswordReset_WithVerifiedUser_SendsResetEmail() {
        // Пользователь найден и email подтверждён
        User foundUser = new User();
        foundUser.setId(1L);
        foundUser.setEmail("user@mail.ru");
        foundUser.setEmailVerified(true);

        when(repository.findByEmailHash("user@mail.ru")).thenReturn(foundUser);
        when(emailProperties.getResetTokenTtlHours()).thenReturn(1);
        when(repository.save(any(User.class))).thenReturn(foundUser);

        userService.initiatePasswordReset("user@mail.ru");

        // Проверяем что токен сброса пароля был установлен
        assertThat(foundUser.getPasswordResetToken()).isNotNull();
        assertThat(foundUser.getPasswordResetExpiresAt()).isNotNull();
        assertThat(foundUser.getPasswordResetExpiresAt()).isAfter(LocalDateTime.now());
        verify(repository, times(1)).findByEmailHash("user@mail.ru");
        verify(repository, times(1)).save(foundUser);
        verify(emailService, times(1)).sendPasswordResetEmail(eq("user@mail.ru"), anyString(), anyString());
    }

    @Test
    void initiatePasswordReset_WithNonExistentUser_DoesNothingSilently() {
        // Пользователь не найден — молча ничего не делаем (защита от перечисления)
        when(repository.findByEmailHash("unknown@mail.ru")).thenReturn(null);

        userService.initiatePasswordReset("unknown@mail.ru");

        verify(repository, times(1)).findByEmailHash("unknown@mail.ru");
        verify(repository, never()).save(any(User.class));
        verify(emailService, never()).sendPasswordResetEmail(anyString(), anyString(), anyString());
    }

    @Test
    void initiatePasswordReset_WithUnverifiedEmail_DoesNothingSilently() {
        // Пользователь найден, но email не подтверждён — молча ничего не делаем
        User foundUser = new User();
        foundUser.setId(1L);
        foundUser.setEmail("user@mail.ru");
        foundUser.setEmailVerified(false);

        when(repository.findByEmailHash("user@mail.ru")).thenReturn(foundUser);

        userService.initiatePasswordReset("user@mail.ru");

        verify(repository, times(1)).findByEmailHash("user@mail.ru");
        verify(repository, never()).save(any(User.class));
        verify(emailService, never()).sendPasswordResetEmail(anyString(), anyString(), anyString());
    }

    // ===== resetPassword =====

    @Test
    void resetPassword_WithValidToken_UpdatesPasswordAndClearsToken() {
        // Подготавливаем пользователя с валидным токеном сброса
        String rawToken = "reset-token-123";
        String tokenHash = UserServiceImpl.sha256(rawToken);
        User foundUser = new User();
        foundUser.setId(1L);
        foundUser.setPasswordResetToken(tokenHash);
        foundUser.setPasswordResetExpiresAt(LocalDateTime.now().plusHours(1));
        foundUser.setPassword("oldEncodedPassword");

        when(repository.findByPasswordResetToken(tokenHash)).thenReturn(foundUser);
        when(passwordEncoder.encode("newPassword123")).thenReturn("$2a$10$newEncodedPassword");
        when(repository.save(any(User.class))).thenReturn(foundUser);

        userService.resetPassword(rawToken, "newPassword123");

        assertThat(foundUser.getPassword()).isEqualTo("$2a$10$newEncodedPassword");
        assertThat(foundUser.getPasswordResetToken()).isNull();
        assertThat(foundUser.getPasswordResetExpiresAt()).isNull();
        verify(repository, times(1)).findByPasswordResetToken(tokenHash);
        verify(passwordEncoder, times(1)).encode("newPassword123");
        verify(repository, times(1)).save(foundUser);
    }

    @Test
    void resetPassword_WithInvalidToken_ThrowsTokenExpiredException() {
        // Токен не найден в БД
        String rawToken = "invalid-reset-token";
        String tokenHash = UserServiceImpl.sha256(rawToken);

        when(repository.findByPasswordResetToken(tokenHash)).thenReturn(null);

        assertThatThrownBy(() -> userService.resetPassword(rawToken, "newPassword"))
                .isInstanceOf(TokenExpiredException.class)
                .hasMessage("Невалидный токен сброса пароля");

        verify(repository, never()).save(any(User.class));
        verify(passwordEncoder, never()).encode(anyString());
    }

    @Test
    void resetPassword_WithExpiredToken_ThrowsTokenExpiredException() {
        // Токен найден, но срок истёк
        String rawToken = "expired-reset-token";
        String tokenHash = UserServiceImpl.sha256(rawToken);
        User foundUser = new User();
        foundUser.setId(1L);
        foundUser.setPasswordResetToken(tokenHash);
        foundUser.setPasswordResetExpiresAt(LocalDateTime.now().minusHours(1));

        when(repository.findByPasswordResetToken(tokenHash)).thenReturn(foundUser);

        assertThatThrownBy(() -> userService.resetPassword(rawToken, "newPassword"))
                .isInstanceOf(TokenExpiredException.class)
                .hasMessage("Токен сброса пароля истёк");

        verify(repository, never()).save(any(User.class));
        verify(passwordEncoder, never()).encode(anyString());
    }

    // ===== changeEmail =====

    @Test
    void changeEmail_Success_UpdatesEmailAndSendsVerification() {
        // Пользователь найден, новый email свободен
        User foundUser = new User();
        foundUser.setId(1L);
        foundUser.setEmail("old@mail.ru");
        foundUser.setEmailVerified(true);

        when(repository.findById(1L)).thenReturn(Optional.of(foundUser));
        when(repository.findByEmailHash("new@mail.ru")).thenReturn(null);
        when(emailProperties.getVerificationTokenTtlHours()).thenReturn(24);
        when(repository.saveAndFlush(any(User.class))).thenReturn(foundUser);

        userService.changeEmail(1L, "new@mail.ru");

        // Проверяем обновление email и сброс верификации
        assertThat(foundUser.getEmail()).isEqualTo("new@mail.ru");
        assertThat(foundUser.isEmailVerified()).isFalse();
        assertThat(foundUser.getEmailVerificationToken()).isNotNull();
        assertThat(foundUser.getEmailVerificationExpiresAt()).isNotNull();
        assertThat(foundUser.getEmailVerificationExpiresAt()).isAfter(LocalDateTime.now());
        verify(repository, times(1)).findById(1L);
        verify(repository, times(1)).saveAndFlush(foundUser);
        verify(emailService, times(1)).sendVerificationEmail(eq("new@mail.ru"), anyString(), anyString());
    }

    @Test
    void changeEmail_EmailAlreadyTaken_ThrowsIllegalArgumentException() {
        // Пользователь найден, но новый email занят другим пользователем
        User foundUser = new User();
        foundUser.setId(1L);
        foundUser.setEmail("old@mail.ru");

        User otherUser = new User();
        otherUser.setId(2L);
        otherUser.setEmail("taken@mail.ru");

        when(repository.findById(1L)).thenReturn(Optional.of(foundUser));
        when(repository.findByEmailHash("taken@mail.ru")).thenReturn(otherUser);

        assertThatThrownBy(() -> userService.changeEmail(1L, "taken@mail.ru"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Email taken@mail.ru уже используется");

        verify(repository, never()).saveAndFlush(any(User.class));
        verify(emailService, never()).sendVerificationEmail(anyString(), anyString(), anyString());
    }

    @Test
    void changeEmail_SameEmailAllowed_DoesNotThrowException() {
        // Пользователь меняет email на тот же самый — не должно быть исключения
        User foundUser = new User();
        foundUser.setId(1L);
        foundUser.setEmail("same@mail.ru");
        foundUser.setEmailVerified(true);

        when(repository.findById(1L)).thenReturn(Optional.of(foundUser));
        when(repository.findByEmailHash("same@mail.ru")).thenReturn(foundUser);
        when(emailProperties.getVerificationTokenTtlHours()).thenReturn(24);
        when(repository.saveAndFlush(any(User.class))).thenReturn(foundUser);

        userService.changeEmail(1L, "same@mail.ru");

        // Email остался тем же, но верификация сброшена
        assertThat(foundUser.getEmail()).isEqualTo("same@mail.ru");
        assertThat(foundUser.isEmailVerified()).isFalse();
        verify(repository, times(1)).saveAndFlush(foundUser);
        verify(emailService, times(1)).sendVerificationEmail(eq("same@mail.ru"), anyString(), anyString());
    }

    @Test
    void changeEmail_UserNotFound_ThrowsUserNotFoundException() {
        // Пользователь не найден
        when(repository.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> userService.changeEmail(999L, "new@mail.ru"))
                .isInstanceOf(UserNotFoundException.class)
                .hasMessage("User not found with id: 999");

        verify(repository, never()).saveAndFlush(any(User.class));
        verify(emailService, never()).sendVerificationEmail(anyString(), anyString(), anyString());
    }

    // ===== updateLastActiveAt =====

    @Test
    void updateLastActiveAt_CallsRepository() {
        userService.updateLastActiveAt(1L);

        verify(repository, times(1)).updateLastActiveAt(eq(1L), any(LocalDateTime.class));
    }

    // ===== findInactiveUsersForReminder =====

    @Test
    void findInactiveUsersForReminder_ReturnsFirstReminder() {
        user.setReminderCount(0);
        when(repository.findInactiveUsersForReminder(any(LocalDateTime.class), eq(3)))
                .thenReturn(List.of(user));

        List<User> result = userService.findInactiveUsersForReminder(7);

        assertThat(result).hasSize(1);
    }

    @Test
    void findInactiveUsersForReminder_FiltersSecondReminderByInterval() {
        // Второе напоминание — через 14 дней после первого. Отправлено 5 дней назад — рано.
        user.setReminderCount(1);
        user.setLastReminderSentAt(LocalDateTime.now().minusDays(5));
        when(repository.findInactiveUsersForReminder(any(LocalDateTime.class), eq(3)))
                .thenReturn(List.of(user));

        List<User> result = userService.findInactiveUsersForReminder(7);

        assertThat(result).isEmpty();
    }

    @Test
    void findInactiveUsersForReminder_AllowsSecondReminderAfterInterval() {
        // Второе напоминание — через 14 дней. Отправлено 15 дней назад — пора.
        user.setReminderCount(1);
        user.setLastReminderSentAt(LocalDateTime.now().minusDays(15));
        when(repository.findInactiveUsersForReminder(any(LocalDateTime.class), eq(3)))
                .thenReturn(List.of(user));

        List<User> result = userService.findInactiveUsersForReminder(7);

        assertThat(result).hasSize(1);
    }

    @Test
    void findInactiveUsersForReminder_AllowsThirdReminderAfter30Days() {
        // Третье напоминание — через 30 дней. Отправлено 31 день назад — пора.
        user.setReminderCount(2);
        user.setLastReminderSentAt(LocalDateTime.now().minusDays(31));
        when(repository.findInactiveUsersForReminder(any(LocalDateTime.class), eq(3)))
                .thenReturn(List.of(user));

        List<User> result = userService.findInactiveUsersForReminder(7);

        assertThat(result).hasSize(1);
    }

    // ===== markReminderSent =====

    @Test
    void markReminderSent_IncrementsCountAndSetsTimestamp() {
        user.setReminderCount(0);
        when(repository.findById(1L)).thenReturn(Optional.of(user));

        userService.markReminderSent(1L);

        assertThat(user.getLastReminderSentAt()).isNotNull();
        assertThat(user.getReminderCount()).isEqualTo(1);
    }

    @Test
    void markReminderSent_UserNotFound_ThrowsException() {
        when(repository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> userService.markReminderSent(99L))
                .isInstanceOf(UserNotFoundException.class);
    }

    // ===== unsubscribeFromReminders (Phase 3.3) =====

    @Test
    void unsubscribeFromReminders_ValidToken_SetsOptOutAndClearsToken() {
        user.setReminderOptOut(false);
        user.setUnsubscribeToken("valid-token");
        user.setPreferredEmailLocale("ru");
        when(repository.findByUnsubscribeToken("valid-token")).thenReturn(user);

        String locale = userService.unsubscribeFromReminders("valid-token");

        assertThat(user.isReminderOptOut()).isTrue();
        assertThat(user.getUnsubscribeToken()).isNull();
        assertThat(locale).isEqualTo("ru");
        // Другое согласие (Task 7) не должно затрагиваться этим вызовом.
        assertThat(user.isTodoReminderEmailEnabled()).isTrue();
    }

    @Test
    void unsubscribeFromReminders_NullToken_ThrowsUserNotFoundException() {
        assertThatThrownBy(() -> userService.unsubscribeFromReminders(null))
                .isInstanceOf(UserNotFoundException.class);
        verify(repository, never()).findByUnsubscribeToken(any());
    }

    @Test
    void unsubscribeFromReminders_BlankToken_ThrowsUserNotFoundException() {
        assertThatThrownBy(() -> userService.unsubscribeFromReminders("   "))
                .isInstanceOf(UserNotFoundException.class);
        verify(repository, never()).findByUnsubscribeToken(any());
    }

    @Test
    void unsubscribeFromReminders_UnknownToken_ThrowsUserNotFoundException() {
        when(repository.findByUnsubscribeToken("not-in-db")).thenReturn(null);

        assertThatThrownBy(() -> userService.unsubscribeFromReminders("not-in-db"))
                .isInstanceOf(UserNotFoundException.class);
    }

    // ===== unsubscribeFromTodoReminders (Task 7) =====

    @Test
    void unsubscribeFromTodoReminders_ValidToken_ClearsFlagAndToken() {
        user.setTodoReminderEmailEnabled(true);
        user.setReminderOptOut(false);
        user.setUnsubscribeToken("valid-token");
        user.setPreferredEmailLocale("ru");
        when(repository.findByUnsubscribeToken("valid-token")).thenReturn(user);

        String locale = userService.unsubscribeFromTodoReminders("valid-token");

        assertThat(user.isTodoReminderEmailEnabled()).isFalse();
        assertThat(user.getUnsubscribeToken()).isNull();
        assertThat(locale).isEqualTo("ru");
        // Другое согласие (маркетинговые reminder'ы) не должно затрагиваться этим вызовом.
        assertThat(user.isReminderOptOut()).isFalse();
    }

    @Test
    void unsubscribeFromTodoReminders_NullToken_ThrowsUserNotFoundException() {
        assertThatThrownBy(() -> userService.unsubscribeFromTodoReminders(null))
                .isInstanceOf(UserNotFoundException.class);
        verify(repository, never()).findByUnsubscribeToken(any());
    }

    @Test
    void unsubscribeFromTodoReminders_BlankToken_ThrowsUserNotFoundException() {
        assertThatThrownBy(() -> userService.unsubscribeFromTodoReminders("   "))
                .isInstanceOf(UserNotFoundException.class);
        verify(repository, never()).findByUnsubscribeToken(any());
    }

    @Test
    void unsubscribeFromTodoReminders_UnknownToken_ThrowsUserNotFoundException() {
        when(repository.findByUnsubscribeToken("not-in-db")).thenReturn(null);

        assertThatThrownBy(() -> userService.unsubscribeFromTodoReminders("not-in-db"))
                .isInstanceOf(UserNotFoundException.class);
    }

    // ===== findOnboardingReminderCandidates / markOnboardingReminderSent (Phase 3.3) =====

    @Test
    void findOnboardingReminderCandidates_DelegatesToRepository() {
        when(repository.findOnboardingReminderCandidates(any(LocalDateTime.class)))
                .thenReturn(List.of(user));

        List<User> result = userService.findOnboardingReminderCandidates(3);

        assertThat(result).hasSize(1);
        ArgumentCaptor<LocalDateTime> thresholdCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(repository).findOnboardingReminderCandidates(thresholdCaptor.capture());
        // threshold should be ~3 days in the past (allow some skew for test execution time)
        assertThat(thresholdCaptor.getValue())
                .isBefore(LocalDateTime.now().minusDays(3).plusSeconds(5))
                .isAfter(LocalDateTime.now().minusDays(3).minusSeconds(5));
    }

    @Test
    void markOnboardingReminderSent_SetsFlag() {
        user.setOnboardingReminderSent(false);
        when(repository.findById(1L)).thenReturn(Optional.of(user));

        userService.markOnboardingReminderSent(1L);

        assertThat(user.isOnboardingReminderSent()).isTrue();
    }

    @Test
    void markOnboardingReminderSent_UserNotFound_ThrowsException() {
        when(repository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> userService.markOnboardingReminderSent(99L))
                .isInstanceOf(UserNotFoundException.class);
    }

    // ===== issueUnsubscribeToken (Phase 3.3 + unsubscribe) =====

    @Test
    void issueUnsubscribeToken_GeneratesAndPersistsToken() {
        when(repository.findById(1L)).thenReturn(Optional.of(user));

        String token = userService.issueUnsubscribeToken(1L);

        // 32 random bytes → 64 hex chars
        assertThat(token).hasSize(64).matches("[0-9a-f]+");
        assertThat(user.getUnsubscribeToken()).isEqualTo(token);
    }

    @Test
    void issueUnsubscribeToken_OverwritesPreviousToken() {
        user.setUnsubscribeToken("old-token");
        when(repository.findById(1L)).thenReturn(Optional.of(user));

        String newToken = userService.issueUnsubscribeToken(1L);

        assertThat(newToken).isNotEqualTo("old-token");
        assertThat(user.getUnsubscribeToken()).isEqualTo(newToken);
    }

    @Test
    void issueUnsubscribeToken_UserNotFound_ThrowsException() {
        when(repository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> userService.issueUnsubscribeToken(99L))
                .isInstanceOf(UserNotFoundException.class);
    }

    // ===== updateSortPreferences (Task 5) =====

    @Test
    void updateSortPreferences_PartialUpdate_UpdatesOnlyProvidedFields() {
        Long userId = 1L;
        User existing = new User();
        existing.setId(userId);
        existing.setEmail("u@todolist.ru");
        existing.setPassword("hash");
        existing.setListsSortMode("CREATED_AT");
        existing.setListsSortDirection("DESC");
        existing.setTodosSortMode("CREATED_AT");
        existing.setTodosSortDirection("DESC");

        when(repository.findById(userId)).thenReturn(Optional.of(existing));
        when(repository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(mapper.toDto(any(User.class))).thenAnswer(inv -> {
            User u = inv.getArgument(0);
            UserDto dto = new UserDto();
            dto.setId(u.getId());
            dto.setListsSortMode(u.getListsSortMode());
            dto.setListsSortDirection(u.getListsSortDirection());
            dto.setTodosSortMode(u.getTodosSortMode());
            dto.setTodosSortDirection(u.getTodosSortDirection());
            return dto;
        });

        ru.mngerasimenko.todolist.dto.SortPreferencesRequest req =
                new ru.mngerasimenko.todolist.dto.SortPreferencesRequest();
        req.setListsSortMode("ALPHABETICAL");
        // listsSortDirection не передан — должен остаться DESC
        req.setTodosSortMode("MANUAL");

        // Мокируем кэши — проверяем что evictUserCache очищает оба кэша по email
        org.springframework.cache.Cache mockUsersMe = mock(org.springframework.cache.Cache.class);
        org.springframework.cache.Cache mockUserAuth = mock(org.springframework.cache.Cache.class);
        when(cacheManager.getCache(ru.mngerasimenko.todolist.config.RedisCacheConfig.USERS_ME))
                .thenReturn(mockUsersMe);
        when(cacheManager.getCache(ru.mngerasimenko.todolist.config.RedisCacheConfig.USER_AUTH))
                .thenReturn(mockUserAuth);

        UserDto result = userService.updateSortPreferences(userId, "u@todolist.ru", req);

        assertThat(result.getListsSortMode()).isEqualTo("ALPHABETICAL");
        assertThat(result.getListsSortDirection()).isEqualTo("DESC");
        assertThat(result.getTodosSortMode()).isEqualTo("MANUAL");
        assertThat(result.getTodosSortDirection()).isEqualTo("DESC");
        verify(repository).saveAndFlush(existing);
        // В unit-тесте TransactionSynchronizationManager неактивен — evict вызывается сразу
        verify(mockUsersMe).evict("u@todolist.ru");
        verify(mockUserAuth).evict("u@todolist.ru");
    }

    @Test
    void updateSortPreferences_AllFieldsNull_NoOp_DoesNotSave() {
        Long userId = 1L;
        User existing = new User();
        existing.setId(userId);
        existing.setEmail("u@todolist.ru");
        existing.setPassword("hash");
        existing.setListsSortMode("ALPHABETICAL");
        existing.setListsSortDirection("ASC");

        when(repository.findById(userId)).thenReturn(Optional.of(existing));
        when(mapper.toDto(existing)).thenAnswer(inv -> {
            UserDto dto = new UserDto();
            dto.setId(existing.getId());
            dto.setListsSortMode(existing.getListsSortMode());
            dto.setListsSortDirection(existing.getListsSortDirection());
            return dto;
        });

        ru.mngerasimenko.todolist.dto.SortPreferencesRequest req =
                new ru.mngerasimenko.todolist.dto.SortPreferencesRequest();
        // все поля null

        UserDto result = userService.updateSortPreferences(userId, "u@todolist.ru", req);

        assertThat(result.getListsSortMode()).isEqualTo("ALPHABETICAL");
        assertThat(result.getListsSortDirection()).isEqualTo("ASC");
        // saveAndFlush НЕ должен вызываться — no-op
        verify(repository, never()).saveAndFlush(any());
        // При no-op cache evict НЕ должен происходить — cache актуальный
        verify(cacheManager, never()).getCache(anyString());
    }

    @Test
    void updateSortPreferences_UserNotFound_ThrowsException() {
        when(repository.findById(999L)).thenReturn(Optional.empty());

        ru.mngerasimenko.todolist.dto.SortPreferencesRequest req =
                new ru.mngerasimenko.todolist.dto.SortPreferencesRequest();
        req.setListsSortMode("ALPHABETICAL");

        assertThatThrownBy(() -> userService.updateSortPreferences(999L, "x@todolist.ru", req))
                .isInstanceOf(UserNotFoundException.class);

        verify(repository, never()).saveAndFlush(any());
        // При исключении evict кэша не должен вызываться
        verify(cacheManager, never()).getCache(anyString());
    }

    @Test
    void updateName_ExistingUser_UpdatesNameAndReturnsDto() {
        when(repository.findById(1L)).thenReturn(Optional.of(user));
        when(repository.saveAndFlush(user)).thenReturn(user);
        when(mapper.toDto(user)).thenReturn(userDto);

        UserDto result = userService.updateName(1L, "Новое Имя");

        assertThat(user.getName()).isEqualTo("Новое Имя");
        verify(repository).saveAndFlush(user);
        assertThat(result).isEqualTo(userDto);
    }

    @Test
    void updateName_UserNotFound_Throws() {
        when(repository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> userService.updateName(99L, "X"))
                .isInstanceOf(UserNotFoundException.class);
    }

    // ===== changePassword =====

    @Test
    void changePassword_ValidCurrent_EncodesNewAndRevokesTokens() {
        when(repository.findById(1L)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("password", "password")).thenReturn(true);
        when(passwordEncoder.encode("newSecret")).thenReturn("ENC(newSecret)");
        when(repository.saveAndFlush(user)).thenReturn(user);

        userService.changePassword(1L, "password", "newSecret");

        assertThat(user.getPassword()).isEqualTo("ENC(newSecret)");
        verify(repository).saveAndFlush(user);
        verify(refreshTokenService).revokeAllForUser(1L);
    }

    @Test
    void changePassword_WrongCurrent_ThrowsAndDoesNotRevoke() {
        when(repository.findById(1L)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("wrong", "password")).thenReturn(false);

        assertThatThrownBy(() -> userService.changePassword(1L, "wrong", "newSecret"))
                .isInstanceOf(IllegalArgumentException.class);

        verify(repository, never()).saveAndFlush(any());
        verify(refreshTokenService, never()).revokeAllForUser(anyLong());
    }

    @Test
    void changePassword_NewEqualsCurrent_ThrowsBeforeSave() {
        when(repository.findById(1L)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("password", "password")).thenReturn(true);

        assertThatThrownBy(() -> userService.changePassword(1L, "password", "password"))
                .isInstanceOf(IllegalArgumentException.class);

        verify(repository, never()).saveAndFlush(any());
        verify(refreshTokenService, never()).revokeAllForUser(anyLong());
    }

    @Test
    void changePassword_UserNotFound_Throws() {
        when(repository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> userService.changePassword(99L, "a", "b"))
                .isInstanceOf(UserNotFoundException.class);
    }

    @Test
    void changePassword_RevokeThrows_PropagatesException() {
        when(repository.findById(1L)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("password", "password")).thenReturn(true);
        when(passwordEncoder.encode("newSecret")).thenReturn("ENC(newSecret)");
        when(repository.saveAndFlush(user)).thenReturn(user);
        doThrow(new RuntimeException("db down")).when(refreshTokenService).revokeAllForUser(1L);

        assertThatThrownBy(() -> userService.changePassword(1L, "password", "newSecret"))
                .isInstanceOf(RuntimeException.class);
    }

    // ===== устойчивость afterCommit-колбэков к сбою Redis =====

    /**
     * Сбой Redis в ПЕРВОМ afterCommit-колбэке не должен ни ронять ответ (Spring зовёт
     * {@code afterCommit} уже после коммита и пробрасывает исключение вызывающему →
     * HTTP 500 на успешно применённой правке), ни срывать ВТОРОЙ колбэк: фаза
     * {@code afterCommit} в Spring идёт без try/catch между колбэками.
     *
     * <p>Смена email регистрирует ровно два evict-колбэка — по старому и по новому email —
     * поэтому проверка «второй всё равно вызван» здесь натуральная, а не ручная
     * регистрацией синхронизации.
     */
    @Test
    void updateUser_ChangedEmail_AfterCommitRedisFailureIsLoggedAndSecondCallbackStillRuns() {
        User updated = new User();
        updated.setId(1L);
        updated.setName("user");
        updated.setEmail("new@mail.ru");
        updated.setPassword("ENC(newpass)");

        when(repository.findById(1L)).thenReturn(Optional.of(user));
        when(repository.findByEmailHash(anyString())).thenReturn(null); // новый email не занят
        when(passwordEncoder.encode("newpass")).thenReturn("ENC(newpass)");
        when(repository.save(any(User.class))).thenReturn(updated);
        when(mapper.toDto(updated)).thenReturn(userDto);

        org.springframework.cache.Cache usersMe = mock(org.springframework.cache.Cache.class);
        org.springframework.cache.Cache userAuth = mock(org.springframework.cache.Cache.class);
        // Падает evict users-me. user-auth того же колбэка всё равно должен быть вызван:
        // это другой ключ, а не другой колбэк.
        doThrow(new RedisConnectionFailureException("connection refused"))
                .when(usersMe).evict(any());
        lenient().when(cacheManager.getCache(RedisCacheConfig.USERS_ME)).thenReturn(usersMe);
        lenient().when(cacheManager.getCache(RedisCacheConfig.USER_AUTH)).thenReturn(userAuth);

        Logger logger = (Logger) LoggerFactory.getLogger(UserServiceImpl.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        TransactionSynchronizationManager.initSynchronization();
        try {
            UserDto dto = new UserDto();
            dto.setEmail("new@mail.ru");
            dto.setPassword("newpass");
            dto.setName("user");

            userService.updateUser(1L, dto);

            // Прогоняет фазы коммита как Spring; без перехвата в колбэке упавший
            // eviction обрывает фазу и второй колбэк не вызывается.
            TransactionCommitTestUtils.driveCommit();

            // 1) Сбой залогирован со стектрейсом (throwable в событии — не текст один)
            ILoggingEvent failure = appender.list.stream()
                    .filter(e -> e.getFormattedMessage().contains("afterCommit failed"))
                    .reduce((first, second) -> second)
                    .orElseThrow(() -> new AssertionError(
                            "сбой Redis в afterCommit не залогирован; лог: " + appender.list));
            assertThat(failure.getThrowableProxy()).isNotNull();
            assertThat(failure.getThrowableProxy().getClassName())
                    .isEqualTo(RedisConnectionFailureException.class.getName());
            assertThat(failure.getThrowableProxy().getStackTraceElementProxyArray()).isNotEmpty();

            // 2) Второй колбэк (evict по НОВОМУ email) вызван несмотря на сбой первого.
            //    user-auth обоих колбэков тоже: сбой users-me не должен оставлять старый hash.
            verify(usersMe).evict("new@mail.ru");
            verify(userAuth).evict("user@mail.ru");
            verify(userAuth).evict("new@mail.ru");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            logger.detachAppender(appender);
        }
    }
}
