# Smart Attendance System

A Java web app for managing class attendance. Professors can take attendance on a laptop, and students can scan a QR code to check in from their phones.

## What each user can do

- **Professor:** Open a class session, display a rotating QR code, or manually mark students as present, absent, or late.
- **Student:** Check in, view attendance by subject, and see how many classes to attend to reach 75%.
- **Admin:** Manage accounts and subjects, enroll students, import accounts from CSV, export attendance reports, and correct locked records with a reason.

## Built with

Java 21 runs the server, HTML and CSS provide the browser interface, and ZXing generates QR codes. The app is hosted on Render, with attendance records stored in PostgreSQL on Neon.

## Java concepts demonstrated

### Object-oriented programming

- **Encapsulation:** The `User` class stores the username, name, and role in `private final` fields. Other classes can read these values through methods but cannot change them directly.
- **Abstraction:** The abstract `User` class defines what every user has in common and requires each role to provide a `renderDashboard()` method.
- **Inheritance:** `ProfessorUser`, `StudentUser`, and `AdminUser` extend `User`, so they reuse the same account fields and methods.
- **Polymorphism:** The server calls `u.renderDashboard(c, s)` for every user. Java selects the correct dashboard based on which type of user is signed in.
- **Interfaces:** `Exportable` defines how to write a report. `AttendanceCsvReport` implements that interface to produce the attendance CSV.

### Other Java concepts

- **File handling:** `Files.writeString()` appends successful logins and admin corrections to `audit.log` without overwriting earlier entries.
- **Exception handling:** If an account import fails, the transaction rolls back so that only part of the class roster is not accidentally imported.
- **Database connectivity:** JDBC and prepared statements connect Java to PostgreSQL to save and retrieve accounts, subjects, and attendance.
- **Collections and concurrency:** `ConcurrentHashMap` stores active login sessions and temporary QR tokens while the server handles requests from multiple users.
