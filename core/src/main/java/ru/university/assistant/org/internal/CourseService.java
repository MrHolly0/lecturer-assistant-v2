package ru.university.assistant.org.internal;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.Set;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import ru.university.assistant.iam.api.AccountStateApi;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.university.assistant.iam.api.AuthenticatedUser;
import ru.university.assistant.iam.api.InvitationApi;
import ru.university.assistant.iam.api.InvitationResponse;
import ru.university.assistant.iam.api.PersonRole;
import ru.university.assistant.iam.api.PersonStatus;
import ru.university.assistant.org.api.BanCourseMemberRequest;
import ru.university.assistant.org.api.AddCourseMemberRequest;
import ru.university.assistant.org.api.Course;
import ru.university.assistant.org.api.CourseAccessApi;
import ru.university.assistant.org.api.CourseBan;
import ru.university.assistant.org.api.CourseDetails;
import ru.university.assistant.org.api.CourseMembershipApi;
import ru.university.assistant.org.api.CourseMember;
import ru.university.assistant.org.api.CourseMemberCandidate;
import ru.university.assistant.org.api.CourseRole;
import ru.university.assistant.org.api.GroupMismatchException;
import ru.university.assistant.org.api.GroupSelectionRequiredException;
import ru.university.assistant.org.api.CreateCourseInvitationRequest;
import ru.university.assistant.org.api.CreateCourseRequest;
import ru.university.assistant.org.api.CreateStudyGroupRequest;
import ru.university.assistant.org.api.StudyGroup;
import ru.university.assistant.shared.api.UuidV7;
import ru.university.assistant.shared.api.CommandIdempotency;

@Service
public class CourseService implements CourseMembershipApi, CourseAccessApi {
    private final CourseRepository courses;
    private final InvitationApi invitations;
    private final AccountStateApi accounts;
    private final Validator validator;
    private final CommandIdempotency commands;
    private final GroupFormatService groupFormat;

    CourseService(CourseRepository courses, InvitationApi invitations, AccountStateApi accounts, Validator validator,
            CommandIdempotency commands, GroupFormatService groupFormat) {
        this.courses = courses;
        this.accounts = accounts;
        this.invitations = invitations;
        this.validator = validator;
        this.commands = commands;
        this.groupFormat = groupFormat;
    }

    @Transactional
    public Course createCourse(AuthenticatedUser user, CreateCourseRequest request, String key) {
        if (user.role() != PersonRole.ADMIN && user.role() != PersonRole.LECTURER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only admins and lecturers can create courses");
        }
        return commands.execute(user.id(), "POST /courses", key, commands.hash(request), Course.class,
                () -> createCourse(user, request));
    }

    @Transactional
    public StudyGroup createGroup(AuthenticatedUser user, UUID courseId, CreateStudyGroupRequest request, String key) {
        requireManage(user, courseId);
        return commands.execute(user.id(), "POST /courses/" + courseId + "/groups", key, commands.hash(request),
                StudyGroup.class, () -> createGroup(user, courseId, request));
    }

    @Transactional
    public Course createCourse(AuthenticatedUser user, CreateCourseRequest request) {
        if (user.role() != PersonRole.ADMIN && user.role() != PersonRole.LECTURER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only admins and lecturers can create courses");
        }
        Course course = courses.create(UuidV7.generate(), user.id(), request.title().trim());
        courses.addMember(course.id(), user.id(), CourseRole.LECTURER);
        return course;
    }

    public List<Course> listCourses(AuthenticatedUser user) {
        return courses.listForPerson(user.id(), user.role() == PersonRole.ADMIN);
    }

    public CourseDetails getCourse(AuthenticatedUser user, UUID courseId) {
        Course course = visibleCourse(user, courseId);
        CourseRole myRole = courses.findMemberRole(courseId, user.id()).orElse(null);
        return new CourseDetails(
                course.id(),
                course.title(),
                course.ownerPersonId(),
                course.archived(),
                myRole,
                canManage(user, myRole),
                courses.listMembers(course.id()),
                courses.listGroups(course.id()));
    }

    @Transactional
    public void archiveCourse(AuthenticatedUser user, UUID courseId) {
        requireManage(user, courseId);
        courses.archive(courseId);
    }

    @Transactional
    public void restoreCourse(AuthenticatedUser user, UUID courseId) {
        requireManage(user, courseId);
        courses.restore(courseId);
    }

    @Transactional
    public void hardDeleteCourse(AuthenticatedUser user, UUID courseId) {
        requireManage(user, courseId);
        Course course = courses.findById(courseId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Course not found"));
        if (!course.archived()) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Сначала отправьте курс в архив, потом удаляйте навсегда.");
        }
        courses.delete(courseId);
    }

    public List<CourseMember> listMembers(AuthenticatedUser user, UUID courseId) {
        requireVisible(user, courseId);
        return courses.listMembers(courseId);
    }

    public List<CourseMemberCandidate> findMemberCandidates(AuthenticatedUser user, UUID courseId, String email) {
        requireManage(user, courseId);
        requireActiveCourse(courseId);
        String normalizedEmail = email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
        if (!validator.validate(new EmailLookup(normalizedEmail)).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid email address is required");
        }
        var account = accounts.findActiveByEmail(normalizedEmail).orElse(null);
        if (account == null || courses.isBanned(courseId, account.id())) {
            return List.of();
        }
        boolean alreadyMember = courses.findMemberRole(courseId, account.id()).isPresent();
        return List.of(new CourseMemberCandidate(account.id(), account.displayName(), alreadyMember));
    }

    @Transactional
    public CourseMember addExistingMember(AuthenticatedUser user, UUID courseId, AddCourseMemberRequest request) {
        requireManage(user, courseId);
        Course course = lockActiveCourse(courseId);
        if (request.groupId() != null) {
            if (request.role() != CourseRole.STUDENT) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only students can be assigned to a group");
            }
            if (!courses.groupBelongsToCourse(request.groupId(), courseId)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Group does not belong to course");
            }
        }
        if (course.ownerPersonId().equals(request.personId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Course owner is already a member");
        }
        var account = accounts.lock(request.personId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Active account not found"));
        if (account.status() != PersonStatus.ACTIVE) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Active account not found");
        }
        if (courses.isBanned(courseId, request.personId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access to this course is banned");
        }
        if (!courses.insertMemberIfAbsent(courseId, request.personId(), request.role())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Person is already a course member");
        }
        courses.removeGroupMemberships(courseId, request.personId());
        if (request.groupId() != null) {
            courses.addGroupMember(request.groupId(), request.personId());
        }
        return courses.findMember(courseId, request.personId()).orElseThrow();
    }

    public List<StudyGroup> listGroups(AuthenticatedUser user, UUID courseId) {
        requireVisible(user, courseId);
        return courses.listGroups(courseId);
    }

    public List<CourseMember> listGroupMembers(AuthenticatedUser user, UUID courseId, UUID groupId) {
        requireManage(user, courseId);
        requireGroup(courseId, groupId);
        return courses.listGroupMembers(courseId, groupId);
    }

    @Transactional
    public void assignGroupMember(
            AuthenticatedUser user, UUID courseId, UUID groupId, UUID personId) {
        requireManage(user, courseId);
        requireGroup(courseId, groupId);
        CourseRole role = courses.findMemberRole(courseId, personId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Course member not found"));
        if (role != CourseRole.STUDENT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only students can be assigned to a study group");
        }
        courses.moveGroupMember(courseId, groupId, personId);
    }

    @Transactional
    public void removeGroupMember(
            AuthenticatedUser user, UUID courseId, UUID groupId, UUID personId) {
        requireManage(user, courseId);
        requireGroup(courseId, groupId);
        if (!courses.removeGroupMember(courseId, groupId, personId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Group member not found");
        }
    }

    @Transactional
    public StudyGroup createGroup(AuthenticatedUser user, UUID courseId, CreateStudyGroupRequest request) {
        requireManage(user, courseId);
        var normalized = groupFormat.normalize(request.name(), request.parts());
        courses.lockGroupCreation(courseId);
        var group = normalized.identityKey() == null
                ? courses.createGroup(UuidV7.generate(), courseId, normalized.name())
                : courses.findGroupByCohort(courseId, normalized.identityKey())
                        .orElseGet(() -> courses.getOrCreateGroup(UuidV7.generate(), courseId, normalized.name()));
        groupFormat.attach(group.id(), normalized);
        return group;
    }

    @Transactional
    public void deleteGroup(AuthenticatedUser user, UUID courseId, UUID groupId) {
        requireManage(user, courseId);
        requireGroup(courseId, groupId);
        if (courses.groupUsedBySession(groupId)) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Group is used by lecture history and cannot be deleted");
        }
        courses.deleteGroup(groupId);
    }

    @Transactional
    public InvitationResponse createInvitation(
            AuthenticatedUser user, UUID courseId, CreateCourseInvitationRequest request) {
        requireManage(user, courseId);
        if (request.groupId() != null && !courses.groupBelongsToCourse(request.groupId(), courseId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Group does not belong to course");
        }
        return invitations.createInvitation(
                toPersonRole(request.role()), courseId, request.groupId(), user.id(), request.ttlHours());
    }

    @Transactional
    public void removeMember(AuthenticatedUser user, UUID courseId, UUID personId) {
        requireManage(user, courseId);
        Course course = courses.findById(courseId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Курс не найден"));
        if (course.ownerPersonId().equals(personId)) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Нельзя удалить владельца курса. Сначала назначьте другого лектора-владельца.");
        }
        if (courses.findMemberRole(courseId, personId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Участник не найден в курсе");
        }
        courses.removeMember(courseId, personId);
    }

    @Transactional
    public void changeMemberRole(AuthenticatedUser user, UUID courseId, UUID personId, CourseRole role) {
        requireManage(user, courseId);
        Course course = courses.findById(courseId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Курс не найден"));
        if (courses.findMemberRole(courseId, personId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Участник не найден в курсе");
        }
        if (course.ownerPersonId().equals(personId) && role != CourseRole.LECTURER) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Владелец курса должен оставаться лектором. Сначала передайте владение другому лектору.");
        }
        courses.updateMemberRole(courseId, personId, role);
    }

    @Transactional
    public void changeOwner(AuthenticatedUser user, UUID courseId, UUID newOwnerPersonId) {
        requireManage(user, courseId);
        courses.findById(courseId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Курс не найден"));
        if (courses.findMemberRole(courseId, newOwnerPersonId).isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Новый владелец должен быть участником курса");
        }
        courses.updateMemberRole(courseId, newOwnerPersonId, CourseRole.LECTURER);
        courses.updateOwner(courseId, newOwnerPersonId);
    }

    @Transactional
    public CourseBan ban(AuthenticatedUser user, UUID courseId, BanCourseMemberRequest request) {
        requireManage(user, courseId);
        Course course = courses.findById(courseId).orElseThrow();
        if (request.personId().equals(user.id()) || request.personId().equals(course.ownerPersonId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Cannot ban yourself or the course owner");
        }
        return courses.ban(courseId, request.personId(), request.reason(), user.id());
    }

    @Transactional
    public void unban(AuthenticatedUser user, UUID courseId, UUID personId) {
        requireManage(user, courseId);
        courses.unban(courseId, personId);
    }

    public List<CourseBan> listBans(AuthenticatedUser user, UUID courseId) {
        requireManage(user, courseId);
        return courses.listBans(courseId);
    }

    @Override
    @Transactional
    public void ensureStudentMember(UUID courseId, UUID personId) {
        requireNotBanned(courseId, personId);
        courses.addMemberIfAbsent(courseId, personId, CourseRole.STUDENT);
    }

    @Override
    @Transactional
    public StudyGroup resolveSessionGroup(UUID courseId, UUID groupId, String groupName,
            java.util.Map<String, String> parts) {
        String normalizedName = normalizeGroupName(groupName);
        if ((groupId == null) == (normalizedName == null)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Exactly one of groupId or groupName is required");
        }
        if (groupId != null) {
            return courses.findGroup(courseId, groupId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Group not found"));
        }
        var formatted = groupFormat.normalize(normalizedName, parts);
        courses.lockGroupCreation(courseId);
        var group = formatted.identityKey() == null
                ? courses.getOrCreateGroup(UuidV7.generate(), courseId, formatted.name())
                : courses.findGroupByCohort(courseId, formatted.identityKey())
                        .orElseGet(() -> courses.getOrCreateGroup(UuidV7.generate(), courseId, formatted.name()));
        groupFormat.attach(group.id(), formatted);
        return group;
    }

    @Override
    @Transactional
    public StudyGroup ensureStudentMemberInSessionGroups(
            UUID courseId, UUID personId, List<StudyGroup> allowedGroups, UUID requestedGroupId) {
        if (allowedGroups.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Session has no study groups");
        }
        requireNotBanned(courseId, personId);
        courses.addMemberIfAbsent(courseId, personId, CourseRole.STUDENT);
        CourseRole role = courses.lockMemberRole(courseId, personId);
        if (role != CourseRole.STUDENT) {
            return selectAllowedGroup(allowedGroups, requestedGroupId);
        }
        StudyGroup current = courses.findStudentGroup(courseId, personId).orElse(null);
        if (current == null) {
            StudyGroup selected = selectAllowedGroup(allowedGroups, requestedGroupId);
            courses.addGroupMember(selected.id(), personId);
            return selected;
        }
        if (allowedGroups.stream().noneMatch(group -> group.id().equals(current.id()))) {
            throw new GroupMismatchException(current, allowedGroups);
        }
        return current;
    }

    @Override
    @Transactional
    public void addMemberFromInvitation(UUID courseId, UUID groupId, UUID personId, CourseRole role) {
        requireNotBanned(courseId, personId);
        courses.addMember(courseId, personId, role);
        if (groupId != null) {
            courses.addGroupMember(groupId, personId);
        }
    }

    @Override
    public void requireVisible(AuthenticatedUser user, UUID courseId) {
        visibleCourse(user, courseId);
    }

    @Override
    public boolean canManageVisibleCourse(AuthenticatedUser user, UUID courseId) {
        requireVisible(user, courseId);
        return canManage(user, courses.findMemberRole(courseId, user.id()).orElse(null));
    }

    @Override
    public void requireManage(AuthenticatedUser user, UUID courseId) {
        ensureManage(user, courseId);
    }

    @Override
    public void requireParticipation(UUID courseId, UUID personId) {
        if (!allowedParticipants(courseId, Set.of(personId)).contains(personId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Нет доступа к этому занятию");
        }
    }

    @Override
    public Set<UUID> allowedParticipants(UUID courseId, Set<UUID> personIds) {
        Set<UUID> enabled = accounts.enabledPeople(personIds);
        return courses.participatingPeople(courseId, enabled);
    }

    private void requireNotBanned(UUID courseId, UUID personId) {
        if (courses.isBanned(courseId, personId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Доступ к курсу закрыт преподавателем");
        }
    }

    private Course visibleCourse(AuthenticatedUser user, UUID courseId) {
        requireNotBanned(courseId, user.id());
        Course course = courses.findById(courseId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Course not found"));
        if (user.role() == PersonRole.ADMIN || courses.findMemberRole(courseId, user.id()).isPresent()) {
            return course;
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Course is not visible");
    }

    private void ensureManage(AuthenticatedUser user, UUID courseId) {
        requireNotBanned(courseId, user.id());
        if (user.role() == PersonRole.ADMIN) {
            return;
        }
        CourseRole role = courses.findMemberRole(courseId, user.id())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Course is not visible"));
        if (!canManage(user, role)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Course management is not allowed");
        }
    }

    private boolean canManage(AuthenticatedUser user, CourseRole role) {
        return user.role() == PersonRole.ADMIN || role == CourseRole.LECTURER || role == CourseRole.ASSISTANT;
    }

    private PersonRole toPersonRole(CourseRole role) {
        return switch (role) {
            case LECTURER -> PersonRole.LECTURER;
            case ASSISTANT -> PersonRole.ASSISTANT;
            case STUDENT -> PersonRole.STUDENT;
        };
    }

    private String normalizeGroupName(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim().replaceAll("\\s+", " ");
        return normalized.isEmpty() ? null : normalized;
    }

    private StudyGroup selectAllowedGroup(List<StudyGroup> allowedGroups, UUID requestedGroupId) {
        if (requestedGroupId != null) {
            return allowedGroups.stream()
                    .filter(group -> group.id().equals(requestedGroupId))
                    .findFirst()
                    .orElseThrow(() -> new GroupSelectionRequiredException(allowedGroups));
        }
        if (allowedGroups.size() == 1) {
            return allowedGroups.get(0);
        }
        throw new GroupSelectionRequiredException(allowedGroups);
    }

    private void requireGroup(UUID courseId, UUID groupId) {
        if (!courses.groupBelongsToCourse(groupId, courseId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Group not found");
        }
    }

    private Course requireActiveCourse(UUID courseId) {
        Course course = courses.findById(courseId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Course not found"));
        if (course.archived()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Archived course cannot accept new members");
        }
        return course;
    }

    private Course lockActiveCourse(UUID courseId) {
        Course course = courses.lockById(courseId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Course not found"));
        if (course.archived()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Archived course cannot accept new members");
        }
        return course;
    }

    private record EmailLookup(@NotBlank @Email @Size(max = 254) String email) {}
}
