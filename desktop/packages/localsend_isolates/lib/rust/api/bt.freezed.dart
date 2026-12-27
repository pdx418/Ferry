// GENERATED CODE - DO NOT MODIFY BY HAND
// coverage:ignore-file
// ignore_for_file: type=lint
// ignore_for_file: unused_element, deprecated_member_use, deprecated_member_use_from_same_package, use_function_type_syntax_for_parameters, unnecessary_const, avoid_init_to_null, invalid_override_different_default_values_named, prefer_expression_function_bodies, annotate_overrides, invalid_annotation_target, unnecessary_question_mark

part of 'bt.dart';

// **************************************************************************
// FreezedGenerator
// **************************************************************************

// dart format off
T _$identity<T>(T value) => value;
/// @nodoc
mixin _$RsBtResult {





@override
bool operator ==(Object other) {
  return identical(this, other) || (other.runtimeType == runtimeType&&other is RsBtResult);
}


@override
int get hashCode => runtimeType.hashCode;

@override
String toString() {
  return 'RsBtResult()';
}


}

/// @nodoc
class $RsBtResultCopyWith<$Res>  {
$RsBtResultCopyWith(RsBtResult _, $Res Function(RsBtResult) __);
}


/// Adds pattern-matching-related methods to [RsBtResult].
extension RsBtResultPatterns on RsBtResult {
/// A variant of `map` that fallback to returning `orElse`.
///
/// It is equivalent to doing:
/// ```dart
/// switch (sealedClass) {
///   case final Subclass value:
///     return ...;
///   case _:
///     return orElse();
/// }
/// ```

@optionalTypeArgs TResult maybeMap<TResult extends Object?>({TResult Function( RsBtResult_Done value)?  done,TResult Function( RsBtResult_Failed value)?  failed,TResult Function( RsBtResult_Cancelled value)?  cancelled,required TResult orElse(),}){
final _that = this;
switch (_that) {
case RsBtResult_Done() when done != null:
return done(_that);case RsBtResult_Failed() when failed != null:
return failed(_that);case RsBtResult_Cancelled() when cancelled != null:
return cancelled(_that);case _:
  return orElse();

}
}
/// A `switch`-like method, using callbacks.
///
/// Callbacks receives the raw object, upcasted.
/// It is equivalent to doing:
/// ```dart
/// switch (sealedClass) {
///   case final Subclass value:
///     return ...;
///   case final Subclass2 value:
///     return ...;
/// }
/// ```

@optionalTypeArgs TResult map<TResult extends Object?>({required TResult Function( RsBtResult_Done value)  done,required TResult Function( RsBtResult_Failed value)  failed,required TResult Function( RsBtResult_Cancelled value)  cancelled,}){
final _that = this;
switch (_that) {
case RsBtResult_Done():
return done(_that);case RsBtResult_Failed():
return failed(_that);case RsBtResult_Cancelled():
return cancelled(_that);}
}
/// A variant of `map` that fallback to returning `null`.
///
/// It is equivalent to doing:
/// ```dart
/// switch (sealedClass) {
///   case final Subclass value:
///     return ...;
///   case _:
///     return null;
/// }
/// ```

@optionalTypeArgs TResult? mapOrNull<TResult extends Object?>({TResult? Function( RsBtResult_Done value)?  done,TResult? Function( RsBtResult_Failed value)?  failed,TResult? Function( RsBtResult_Cancelled value)?  cancelled,}){
final _that = this;
switch (_that) {
case RsBtResult_Done() when done != null:
return done(_that);case RsBtResult_Failed() when failed != null:
return failed(_that);case RsBtResult_Cancelled() when cancelled != null:
return cancelled(_that);case _:
  return null;

}
}
/// A variant of `when` that fallback to an `orElse` callback.
///
/// It is equivalent to doing:
/// ```dart
/// switch (sealedClass) {
///   case Subclass(:final field):
///     return ...;
///   case _:
///     return orElse();
/// }
/// ```

@optionalTypeArgs TResult maybeWhen<TResult extends Object?>({TResult Function( List<String> files)?  done,TResult Function( String reason)?  failed,TResult Function()?  cancelled,required TResult orElse(),}) {final _that = this;
switch (_that) {
case RsBtResult_Done() when done != null:
return done(_that.files);case RsBtResult_Failed() when failed != null:
return failed(_that.reason);case RsBtResult_Cancelled() when cancelled != null:
return cancelled();case _:
  return orElse();

}
}
/// A `switch`-like method, using callbacks.
///
/// As opposed to `map`, this offers destructuring.
/// It is equivalent to doing:
/// ```dart
/// switch (sealedClass) {
///   case Subclass(:final field):
///     return ...;
///   case Subclass2(:final field2):
///     return ...;
/// }
/// ```

@optionalTypeArgs TResult when<TResult extends Object?>({required TResult Function( List<String> files)  done,required TResult Function( String reason)  failed,required TResult Function()  cancelled,}) {final _that = this;
switch (_that) {
case RsBtResult_Done():
return done(_that.files);case RsBtResult_Failed():
return failed(_that.reason);case RsBtResult_Cancelled():
return cancelled();}
}
/// A variant of `when` that fallback to returning `null`
///
/// It is equivalent to doing:
/// ```dart
/// switch (sealedClass) {
///   case Subclass(:final field):
///     return ...;
///   case _:
///     return null;
/// }
/// ```

@optionalTypeArgs TResult? whenOrNull<TResult extends Object?>({TResult? Function( List<String> files)?  done,TResult? Function( String reason)?  failed,TResult? Function()?  cancelled,}) {final _that = this;
switch (_that) {
case RsBtResult_Done() when done != null:
return done(_that.files);case RsBtResult_Failed() when failed != null:
return failed(_that.reason);case RsBtResult_Cancelled() when cancelled != null:
return cancelled();case _:
  return null;

}
}

}

/// @nodoc


class RsBtResult_Done extends RsBtResult {
  const RsBtResult_Done({required final  List<String> files}): _files = files,super._();
  

 final  List<String> _files;
 List<String> get files {
  if (_files is EqualUnmodifiableListView) return _files;
  // ignore: implicit_dynamic_type
  return EqualUnmodifiableListView(_files);
}


/// Create a copy of RsBtResult
/// with the given fields replaced by the non-null parameter values.
@JsonKey(includeFromJson: false, includeToJson: false)
@pragma('vm:prefer-inline')
$RsBtResult_DoneCopyWith<RsBtResult_Done> get copyWith => _$RsBtResult_DoneCopyWithImpl<RsBtResult_Done>(this, _$identity);



@override
bool operator ==(Object other) {
  return identical(this, other) || (other.runtimeType == runtimeType&&other is RsBtResult_Done&&const DeepCollectionEquality().equals(other._files, _files));
}


@override
int get hashCode => Object.hash(runtimeType,const DeepCollectionEquality().hash(_files));

@override
String toString() {
  return 'RsBtResult.done(files: $files)';
}


}

/// @nodoc
abstract mixin class $RsBtResult_DoneCopyWith<$Res> implements $RsBtResultCopyWith<$Res> {
  factory $RsBtResult_DoneCopyWith(RsBtResult_Done value, $Res Function(RsBtResult_Done) _then) = _$RsBtResult_DoneCopyWithImpl;
@useResult
$Res call({
 List<String> files
});




}
/// @nodoc
class _$RsBtResult_DoneCopyWithImpl<$Res>
    implements $RsBtResult_DoneCopyWith<$Res> {
  _$RsBtResult_DoneCopyWithImpl(this._self, this._then);

  final RsBtResult_Done _self;
  final $Res Function(RsBtResult_Done) _then;

/// Create a copy of RsBtResult
/// with the given fields replaced by the non-null parameter values.
@pragma('vm:prefer-inline') $Res call({Object? files = null,}) {
  return _then(RsBtResult_Done(
files: null == files ? _self._files : files // ignore: cast_nullable_to_non_nullable
as List<String>,
  ));
}


}

/// @nodoc


class RsBtResult_Failed extends RsBtResult {
  const RsBtResult_Failed({required this.reason}): super._();
  

 final  String reason;

/// Create a copy of RsBtResult
/// with the given fields replaced by the non-null parameter values.
@JsonKey(includeFromJson: false, includeToJson: false)
@pragma('vm:prefer-inline')
$RsBtResult_FailedCopyWith<RsBtResult_Failed> get copyWith => _$RsBtResult_FailedCopyWithImpl<RsBtResult_Failed>(this, _$identity);



@override
bool operator ==(Object other) {
  return identical(this, other) || (other.runtimeType == runtimeType&&other is RsBtResult_Failed&&(identical(other.reason, reason) || other.reason == reason));
}


@override
int get hashCode => Object.hash(runtimeType,reason);

@override
String toString() {
  return 'RsBtResult.failed(reason: $reason)';
}


}

/// @nodoc
abstract mixin class $RsBtResult_FailedCopyWith<$Res> implements $RsBtResultCopyWith<$Res> {
  factory $RsBtResult_FailedCopyWith(RsBtResult_Failed value, $Res Function(RsBtResult_Failed) _then) = _$RsBtResult_FailedCopyWithImpl;
@useResult
$Res call({
 String reason
});




}
/// @nodoc
class _$RsBtResult_FailedCopyWithImpl<$Res>
    implements $RsBtResult_FailedCopyWith<$Res> {
  _$RsBtResult_FailedCopyWithImpl(this._self, this._then);

  final RsBtResult_Failed _self;
  final $Res Function(RsBtResult_Failed) _then;

/// Create a copy of RsBtResult
/// with the given fields replaced by the non-null parameter values.
@pragma('vm:prefer-inline') $Res call({Object? reason = null,}) {
  return _then(RsBtResult_Failed(
reason: null == reason ? _self.reason : reason // ignore: cast_nullable_to_non_nullable
as String,
  ));
}


}

/// @nodoc


class RsBtResult_Cancelled extends RsBtResult {
  const RsBtResult_Cancelled(): super._();
  






@override
bool operator ==(Object other) {
  return identical(this, other) || (other.runtimeType == runtimeType&&other is RsBtResult_Cancelled);
}


@override
int get hashCode => runtimeType.hashCode;

@override
String toString() {
  return 'RsBtResult.cancelled()';
}


}




// dart format on
