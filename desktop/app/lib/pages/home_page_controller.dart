// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'package:flutter/material.dart';
import 'package:localsend_app/pages/home_page.dart';
import 'package:refena_flutter/refena_flutter.dart';

class HomePageVm {
  final PageController controller;
  final HomeTab currentTab;
  final void Function(HomeTab) changeTab;

  HomePageVm({
    required this.controller,
    required this.currentTab,
    required this.changeTab,
  });
}

final homePageControllerProvider = ReduxProvider<HomePageController, HomePageVm>(
  (ref) => HomePageController(),
);

class HomePageController extends ReduxNotifier<HomePageVm> {
  @override
  HomePageVm init() {
    return HomePageVm(
      controller: PageController(),
      currentTab: HomeTab.receive,
      changeTab: (tab) => redux.dispatch(ChangeTabAction(tab)),
    );
  }
}

class ChangeTabAction extends ReduxAction<HomePageController, HomePageVm> {
  final HomeTab tab;

  ChangeTabAction(this.tab);

  @override
  HomePageVm reduce() {
    // Ferry patch (v0.6): PageView 被 AnimatedSwitcher 取代后，
    // controller 不再 attach 到任何 PageView。jumpToPage 在没有 client 时
    // 会抛 "Bad state: No element"（ScrollController.position 里 List.single）。
    //
    // 现在切换 Tab 由 AnimatedSwitcher 的 key 驱动，controller 只是
    // 保留给拖放/键盘导航等历史接口用。所以这里只在真的 attach 时才跳页。
    if (state.controller.hasClients) {
      state.controller.jumpToPage(tab.index);
    }
    return HomePageVm(
      controller: state.controller,
      currentTab: tab,
      changeTab: state.changeTab,
    );
  }
}
