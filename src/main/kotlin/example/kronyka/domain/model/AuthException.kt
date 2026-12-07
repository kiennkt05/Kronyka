package example.kronyka.domain.model

sealed class AuthException(message: String? = null) : RuntimeException(message) {
    class UsernameTaken(username: String) : AuthException("Username '$username' is already taken")
    class InvalidCredentials : AuthException()
    class UserNotFound : AuthException()
}
